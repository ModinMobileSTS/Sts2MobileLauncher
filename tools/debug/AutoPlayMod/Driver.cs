using Godot;
using MegaCrit.Sts2.Core.AutoSlay.Helpers;
using MegaCrit.Sts2.Core.Combat;
using MegaCrit.Sts2.Core.Entities.Players;
using MegaCrit.Sts2.Core.Multiplayer.Game;
using MegaCrit.Sts2.Core.Nodes;
using MegaCrit.Sts2.Core.Nodes.CommonUi;
using MegaCrit.Sts2.Core.Nodes.Ftue;
using MegaCrit.Sts2.Core.Nodes.GodotExtensions;
using MegaCrit.Sts2.Core.Nodes.Screens.CharacterSelect;
using MegaCrit.Sts2.Core.Nodes.Screens.GameOverScreen;
using MegaCrit.Sts2.Core.Nodes.Screens.Map;
using MegaCrit.Sts2.Core.Nodes.Screens.Overlays;
using MegaCrit.Sts2.Core.Random;
using MegaCrit.Sts2.Core.Rooms;
using MegaCrit.Sts2.Core.Runs;
using MegaCrit.Sts2.Core.Saves;

namespace Sts2AutoPlay;

internal sealed partial class Driver : IDisposable
{
    private readonly Request request;
    private readonly Journal log;
    private readonly GameApi api = new();
    private readonly Rng random;
    private readonly NGame game = NGame.Instance ?? throw new InvalidOperationException("Game not initialized");
    private readonly RunManager run = RunManager.Instance;
    private readonly CombatManager combat = CombatManager.Instance;
    private Player player = null!;
    private AbstractRoom? room;
    private string? outcome;
    private bool wonFight;
    private bool subscribed;
    private Node? lastClick;

    internal Driver(Request request, Journal log)
    {
        this.request = request;
        this.log = log;
        random = api.Decisions(request.seed);
    }

    // Always resume in Godot's synchronization context. A blocked UI must not
    // manufacture a healthy heartbeat from a background timer.
    private async Task Wait(int ms = 250)
    {
        await Task.Delay(ms);
        log.Poll();
    }

    private static bool Visible(CanvasItem? node) => node != null && GodotObject.IsInstanceValid(node) &&
        !node.IsQueuedForDeletion() && node.IsVisibleInTree();
    private static bool Ready(NClickableControl? button) => Visible(button) && button!.IsEnabled;

    private bool Click(NClickableControl? button, string action, string? detail = null)
    {
        if (!Ready(button) || button == lastClick) return false;
        lastClick = button;
        // A click can synchronously create or close a selection screen. Record
        // the input first so the action timeline remains in device clock order.
        log.Event(action, detail);
        button!.ForceClick();
        return true;
    }

    private bool Modal()
    {
        var modal = NModalContainer.Instance?.OpenModal;
        if (modal == null) return false;
        switch (modal)
        {
            case NAcceptTutorialsFtue tutorials:
                Click(UiHelper.FindFirst<NVerticalPopup>(tutorials)?.NoButton, "decline_tutorials");
                break;
            case NCombatRulesFtue rules:
                if (rules.GetNodeOrNull<NButton>("RightArrow") is { } next && Ready(next))
                {
                    next.ForceClick(); // same arrow advances each page
                    log.Event("tutorial_page");
                }
                break;
            case NFtue tip:
                Click(tip.GetNodeOrNull<NButton>("%FtueConfirmButton") ??
                    tip.GetNodeOrNull<NButton>("FtuePopup/FtueConfirmButton"), "tutorial", tip.GetType().Name);
                break;
            default:
                // Never accept legal, mod, load-error or abandon confirmations.
                throw new NotSupportedException($"Unexpected modal: {modal.GetType().Name}");
        }
        return true;
    }

    private async Task Launch(string home)
    {
        if (api.Startup?.Invoke(game) is { } startup)
        {
            while (!startup.IsCompleted) await Wait();
            await startup;
        }
        int quiet = 0;
        var tree = game.GetTree();
        while (quiet < 12)
        {
            await game.ToSignal(tree, SceneTree.SignalName.ProcessFrame);
            log.Poll();
            var menu = game.MainMenu;
            quiet = !Visible(menu) || game.Transition.InTransition || NAssetLoader.Instance?.IsProcessing() == true ||
                menu!.GetNodeOrNull<Node>("AndroidDeferredPreloadScreen") != null ? 0 : quiet + 1;
        }
        var main = game.MainMenu!;
        request.Validate(home);
        if (!SaveManager.Instance.SettingsSave.SeenEaDisclaimer)
            throw new InvalidOperationException("Dismiss the EA disclaimer in this isolated profile first");
        var abandon = main.GetNodeOrNull<NButton>("MainMenuTextButtons/AbandonRunButton") ??
            throw new NotSupportedException("Cannot verify menu abandon state");
        if (abandon.Visible || SaveManager.Instance.HasRunSave || run.DebugOnlyGetState() != null)
            throw new InvalidOperationException("Refusing to continue or abandon an existing run");
        log.Phase = "menu";
        log.Event("menu_ready");
        while (Modal() || !Click(main.GetNodeOrNull<NButton>("MainMenuTextButtons/SingleplayerButton"), "singleplayer")) await Wait();

        NCharacterSelectScreen? screen;
        while (true)
        {
            await Wait();
            if (Modal()) continue;
            screen = main.GetNodeOrNull<NCharacterSelectScreen>("Submenus/CharacterSelectScreen");
            if (Visible(screen)) break; // first run goes straight to character selection
            Click(main.GetNodeOrNull<NButton>("Submenus/SingleplayerSubmenu/StandardButton"), "standard");
        }
        log.Phase = "character";
        if (screen!.Lobby.NetService.Type != NetGameType.Singleplayer || screen.Lobby.GameMode != GameMode.Standard)
            throw new InvalidOperationException("Not a standard singleplayer lobby");
        var container = screen.GetNodeOrNull<Node>("CharSelectButtons/ButtonContainer") ??
            throw new NotSupportedException("Character buttons unavailable");
        var available = UiHelper.FindAll<NCharacterSelectButton>(container)
            .Where(b => Visible(b) && !b.IsLocked && !b.IsRandom).ToList();
        var chosen = request.character == "random" && available.Count != 0 ? available[random.NextInt(available.Count)] :
            available.SingleOrDefault(b => string.Equals(b.Character.Id.Entry, request.character, StringComparison.OrdinalIgnoreCase));
        if (chosen == null) throw new InvalidOperationException($"Locked or missing character: {request.character}");
        while (Modal() || !Ready(chosen)) await Wait();
        chosen.Select();
        log.Character = chosen.Character.Id.Entry.ToLowerInvariant();
        log.Event("character_selected");
        var embark = screen.GetNodeOrNull<NButton>("ConfirmButton");
        do { await Wait(); } while (Modal() || !Ready(embark) || !chosen.IsSelected);
        request.Validate(home);
        if (SaveManager.Instance.HasRunSave) throw new InvalidOperationException("An existing run appeared before embark");
        log.Phase = "embark";
        game.DebugSeedOverride = request.seed; // character menu initialization clears this value
        try
        {
            Click(embark, "embark");
            while (run.DebugOnlyGetState() == null) { await Wait(); Modal(); }
        }
        finally { game.DebugSeedOverride = null; }
    }

    internal async Task<string> Play(string home)
    {
        await Launch(home);
        var state = run.DebugOnlyGetState()!;
        if (state.Players.Count != 1 || state.GameMode != GameMode.Standard || run.NetService.Type != NetGameType.Singleplayer)
            throw new InvalidOperationException("Unexpected multiplayer or non-standard run");
        player = state.Players[0];
        if (player.Character.Id.Entry.ToLowerInvariant() != log.Character || state.Rng.StringSeed != request.seed)
            throw new InvalidOperationException($"Unexpected character or seed: {player.Character.Id.Entry}/{state.Rng.StringSeed}");
        combat.CombatWon += Won;
        subscribed = true;
        while (true)
        {
            await Wait();
            if (outcome != null && Visible(game.MainMenu) && !game.Transition.InTransition)
            {
                return outcome;
            }
            if (game.Transition.InTransition || Modal()) continue;
            if (watchUntil != 0 && Journal.Now() > watchUntil) StopWatching();
            var stack = NOverlayStack.Instance;
            var top = stack?.ScreenCount > 0 ? stack.Peek() : null;
            if (top is NGameOverScreen summary)
            {
                Summary(summary, state);
                continue;
            }
            if (outcome != null) continue; // returning to the main menu or its timeline
            if (run.DebugOnlyGetState() != state || run.IsAbandoned)
                throw new InvalidOperationException("Run ended without a game-over screen");
            if (state.CurrentRoom == null || state.CurrentRoom.RoomType == RoomType.Unassigned) continue;
            if (room != state.CurrentRoom)
            {
                room = state.CurrentRoom;
                log.Act = state.CurrentActIndex + 1;
                log.Floor = state.TotalFloor;
                log.Turn = 0;
                ResetRoom();
                log.Phase = RoomPhase(room);
                log.Event("room_entered", room.RoomType.ToString());
            }
            ObserveCombat();
            // Opening the map hides terminal rewards without popping them. The
            // overlay stack is not the active screen again until the map closes.
            if (NMapScreen.Instance is { IsOpen: true } map)
            {
                if (map.IsTraveling || !map.IsTravelEnabled || combat.IsInProgress || api.ChangingRooms?.Invoke(run) == true) continue;
                log.Phase = "map";
                // Only stop after the room and any nested choice have closed.
                // Reaching the requested floor or pressing a button isn't enough.
                if (request.goal switch
                    {
                        "first-fight" => wonFight && log.Cards > 0,
                        "floor" => log.Floor >= request.floor && room.RoomType != RoomType.Map,
                        "first-shop" => purchased,
                        "first-upgrade" => upgraded,
                        "card-screens" => completedRewards >= 2 && previewedRemoval && removedCard,
                        _ => false
                    })
                {
                    log.Event("map_ready");
                    return request.goal.Replace('-', '_');
                }
                Travel(map);
            }
            else if (top != null) await Overlay(top);
            else if (api.ChangingRooms?.Invoke(run) != true && api.Paused?.Invoke(run) != true)
            {
                if (combat.IsInProgress) Combat(); // includes embedded and nested event fights
                else if (player.Creature.IsAlive) Room();
            }
        }
    }

    private void Summary(NGameOverScreen screen, RunState state)
    {
        if (outcome == null)
        {
            ObserveCombat();
            if (run.IsAbandoned) throw new InvalidOperationException("Run abandoned");
            bool victory = run.History?.Win ?? state.CurrentRoom?.IsVictoryRoom ?? false;
            outcome = victory ? "victory" : "defeat";
            log.Phase = "summary";
            log.Event("game_over", outcome);
        }
        if (!Click(screen.GetNodeOrNull<NButton>("%ContinueButton"), "continue_summary"))
            Click(screen.GetNodeOrNull<NButton>("%MainMenuButton"), "finish_summary");
    }

    private void Won(CombatRoom _) => wonFight = true;

    public void Dispose()
    {
        if (subscribed) combat.CombatWon -= Won;
        subscribed = false;
        StopWatching();
        DetachPurchase();
        ClearPending();
    }
}
