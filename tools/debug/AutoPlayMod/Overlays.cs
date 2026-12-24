using Godot;
using MegaCrit.Sts2.Core.AutoSlay.Handlers;
using MegaCrit.Sts2.Core.AutoSlay.Handlers.Screens;
using MegaCrit.Sts2.Core.AutoSlay.Helpers;
using MegaCrit.Sts2.Core.Entities.Merchant;
using MegaCrit.Sts2.Core.Nodes.Cards;
using MegaCrit.Sts2.Core.Nodes.Cards.Holders;
using MegaCrit.Sts2.Core.Nodes.CommonUi;
using MegaCrit.Sts2.Core.Nodes.Events.Custom.CrystalSphere;
using MegaCrit.Sts2.Core.Nodes.Rewards;
using MegaCrit.Sts2.Core.Nodes.Screens;
using MegaCrit.Sts2.Core.Nodes.Screens.CardSelection;
using MegaCrit.Sts2.Core.Nodes.Screens.Overlays;
using MegaCrit.Sts2.Core.Rewards;

namespace Sts2AutoPlay;

internal sealed partial class Driver
{
    // Only UI choices, never the commercial bot's run, room or combat routines.
    private readonly IScreenHandler[] choices = [
        new ChooseABundleScreenHandler(), new ChooseARelicScreenHandler(),
        new DeckCardSelectScreenHandler(), new DeckEnchantScreenHandler(),
        new DeckTransformScreenHandler(), new DeckUpgradeScreenHandler(),
        new SimpleCardSelectScreenHandler()
    ];
    private readonly HashSet<NRewardButton> claimed = [];
    private readonly HashSet<Node> selected = [];
    private IOverlayScreen? previous;
    private int completedRewards;
    private long watchUntil;

    // Observe only while a requested choice is opening. Polling the overlay
    // stack alone timestamps the next tick, long after the expensive _Ready.
    private void WatchSelection()
    {
        if (watchUntil != 0) return;
        watchUntil = Journal.Now() + 5_000_000_000;
        game.GetTree().NodeAdded += SelectionAdded;
    }

    private void StopWatching()
    {
        if (watchUntil == 0) return;
        game.GetTree().NodeAdded -= SelectionAdded;
        watchUntil = 0;
    }

    private void SelectionAdded(Node node)
    {
        if (node is not (NDeckCardSelectScreen or NCardRewardSelectionScreen or NDeckUpgradeSelectScreen)) return;
        StopWatching();
        string kind = node.GetType().Name;
        log.Event("selection_enter", kind, advance: false);
        node.Ready += () => { if (subscribed) log.Event("selection_ready", kind, advance: false); };
        node.TreeExited += () =>
        {
            if (!subscribed) return;
            log.Event("selection_exit", kind, advance: false);
            if (node is NCardRewardSelectionScreen && ReferenceEquals(previous, node) && selected.Count != 0) completedRewards++;
        };
    }

    private async Task Overlay(IOverlayScreen screen)
    {
        if (screen.GetType().Name is "NByrdEvolutionVfx" or "NWuppyReviveVfx") return;
        if (screen is not Control node) throw new NotSupportedException($"Unhandled overlay: {screen.GetType().Name}");
        if (!Visible(node)) return;
        if (screen != previous)
        {
            previous = screen;
            selected.Clear();
            if (screen is NRewardsScreen) log.Phase = "rewards";
            log.Event("overlay", screen.GetType().Name);
            // Choose-a-card ignores presses for the first 350ms. Recheck the
            // active stack and any tutorial before allowing the selection.
            await Wait(400);
            return;
        }
        switch (screen)
        {
            case NCardRewardSelectionScreen or NChooseACardSelectionScreen:
                // Desktop commits on Pressed. Touch controls instead pin this card
                // and enable a separate confirm button, also for in-combat choices.
                if (selected.Count == 0)
                {
                    var cards = UiHelper.FindAll<NCardHolder>(node);
                    static bool Available(NCardHolder h) => Visible(h) && h.CardModel != null;
                    var card = request.reward == "last" ? cards.LastOrDefault(Available) : cards.FirstOrDefault(Available);
                    if (card == null) return;
                    selected.Add(card);
                    log.Event("select_card", card.CardModel!.Id.Entry);
                    card.EmitSignal(NCardHolder.SignalName.Pressed, card);
                }
                else
                    Click(node.GetNodeOrNull<NConfirmButton>("AndroidMobileConfirm"), "confirm_card");
                return;
            case NDeckCardSelectScreen deck when pendingEntry is MerchantCardRemovalEntry:
                MerchantChoice(deck);
                return;
            case NRewardsScreen rewards:
                Rewards(rewards);
                return;
            case NCrystalSphereScreen sphere:
                if (Click(sphere.GetNodeOrNull<NProceedButton>("%ProceedButton"), "sphere_proceed")) return;
                var cell = UiHelper.FindAll<NCrystalSphereCell>(sphere)
                    .FirstOrDefault(c => Ready(c) && c.Entity.IsHidden && !selected.Contains(c));
                if (cell != null && Click(cell, "divine")) selected.Add(cell);
                return;
        }
        switch (node.GetType().Name)
        {
            case "NCombatPileCardSelectScreen": // introduced after 0.103
                if (Click(node.GetNodeOrNull<NConfirmButton>("%Confirm"), "confirm_pile")) return;
                var grid = UiHelper.FindFirst<NCardGrid>(node);
                var holder = grid?.CurrentlyDisplayedCardHolders.FirstOrDefault(h =>
                    Visible(h) && h.CardNode != null && Ready(h.Hitbox) && !selected.Contains(h));
                if (holder != null)
                {
                    selected.Add(holder);
                    grid!.EmitSignal(NCardGrid.SignalName.HolderPressed, holder);
                    log.Event("select_pile");
                }
                return;
        }
        foreach (var handler in choices)
        {
            if (handler.ScreenType != screen.GetType()) continue;
            using var deadline = new CancellationTokenSource(handler.Timeout);
            try
            {
                var task = handler.HandleAsync(random, deadline.Token);
                while (!task.IsCompleted)
                {
                    await Wait();
                    Modal();
                }
                await task;
            }
            catch (OperationCanceledException e) when (deadline.IsCancellationRequested)
            {
                throw new TimeoutException($"Timed out choosing on {screen.GetType().Name}", e);
            }
            finally { deadline.Cancel(); }
            // Some handlers return immediately after sending the selection;
            // don't click again during a deferred close or claim false progress.
            while (NOverlayStack.Instance?.Peek() == screen && Visible(node)) await Wait();
            log.Event("choice_complete", screen.GetType().Name);
            return;
        }
        throw new NotSupportedException($"Unhandled overlay: {screen.GetType().Name}");
    }

    private void MerchantChoice(NDeckCardSelectScreen deck)
    {
        var preview = deck.GetNodeOrNull<Control>("%PreviewContainer");
        if (Visible(preview))
        {
            if (request.shop == "preview-remove" && !previewedRemoval)
                Click(preview!.GetNodeOrNull<NBackButton>("%PreviewCancel"), "deck_cancel_preview");
            else
                confirmingRemoval |= Click(preview!.GetNodeOrNull<NConfirmButton>("%PreviewConfirm"), "deck_confirm_preview");
            return;
        }
        if (selected.Count > 0)
        {
            if (!confirmingRemoval) cancellingRemoval |= Click(deck.GetNodeOrNull<NBackButton>("%Close"), "deck_cancel_service");
            return;
        }
        var grid = UiHelper.FindFirst<NCardGrid>(deck);
        var holder = grid?.CurrentlyDisplayedCardHolders.FirstOrDefault(c => Visible(c) && c.CardNode != null && Ready(c.Hitbox));
        if (holder == null) return;
        selected.Add(holder);
        log.Event("deck_select", holder.CardModel?.Id.Entry);
        grid!.EmitSignal(NCardGrid.SignalName.HolderPressed, holder);
    }

    private void Rewards(NRewardsScreen screen)
    {
        foreach (var button in UiHelper.FindAll<NRewardButton>(screen))
        {
            if (!Visible(button) || button.Reward is not { } reward) continue;
            if (reward is PotionReward && !player.HasOpenPotionSlots) continue;
            if (!button.IsEnabled) return; // claim still in flight, potentially opening a child overlay
            if (claimed.Contains(button)) continue;
            if (reward.GetType().Name == "CardReward" && button != lastClick)
            {
                log.Event("open_reward_selection");
                WatchSelection();
            }
            if (Click(button, "take_reward", reward.GetType().Name)) claimed.Add(button);
            return;
        }
        Click(UiHelper.FindFirst<NProceedButton>(screen), "rewards_proceed");
    }
}
