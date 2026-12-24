using Godot;
using MegaCrit.Sts2.Core.AutoSlay.Helpers;
using MegaCrit.Sts2.Core.Entities.Merchant;
using MegaCrit.Sts2.Core.Entities.RestSite;
using MegaCrit.Sts2.Core.Map;
using MegaCrit.Sts2.Core.Nodes.CommonUi;
using MegaCrit.Sts2.Core.Nodes.Events;
using MegaCrit.Sts2.Core.Nodes.Events.Custom;
using MegaCrit.Sts2.Core.Nodes.GodotExtensions;
using MegaCrit.Sts2.Core.Nodes.RestSite;
using MegaCrit.Sts2.Core.Nodes.Rooms;
using MegaCrit.Sts2.Core.Nodes.Screens.Map;
using MegaCrit.Sts2.Core.Nodes.Screens.Shops;
using MegaCrit.Sts2.Core.Nodes.Screens.TreasureRoomRelic;
using MegaCrit.Sts2.Core.Rooms;

namespace Sts2AutoPlay;

internal sealed partial class Driver
{
    private bool traveling, openedShop, shopped, openedChest;
    private Task? purchase;
    private MerchantEntry? pendingEntry;
    private bool purchased, upgraded, previewedRemoval, removedCard;
    private bool cancellingRemoval, confirmingRemoval, purchaseFailed;
    private long reopenAt;
    private int dialogueClicks;
    private int? upgradesBefore;

    private void ResetRoom()
    {
        traveling = openedShop = shopped = openedChest = false;
        DetachPurchase();
        StopWatching();
        cancellingRemoval = confirmingRemoval = purchaseFailed = false;
        reopenAt = 0;
        upgradesBefore = null;
        lastClick = null;
        dialogueClicks = 0;
        claimed.Clear();
        selected.Clear();
        previous = null;
    }

    private static string RoomPhase(AbstractRoom room) => room.IsVictoryRoom ? "victory" : room.RoomType switch
    {
        RoomType.Monster or RoomType.Elite or RoomType.Boss => "combat",
        RoomType.Event => "event",
        RoomType.Shop => "shop",
        RoomType.Treasure => "treasure",
        RoomType.RestSite => "rest",
        RoomType.Map => "map",
        _ => throw new NotSupportedException($"Unknown room type: {room.RoomType}")
    };

    private void Travel(NMapScreen map)
    {
        if (traveling || !Visible(map)) return;
        var choices = UiHelper.FindAll<NMapPoint>(map);
        choices.RemoveAll(p => p.State != MapPointState.Travelable || !Ready(p));
        if (choices.Count == 0) return;
        var point = choices[random.NextInt(choices.Count)];
        traveling = true;
        // Same local vote as OnRelease, without depending on the map's scroll offset.
        map.OnMapPointSelectedLocally(point);
        log.Event("travel", $"{point.Point.coord.row},{point.Point.coord.col}");
    }

    private void Room()
    {
        log.Phase = RoomPhase(room!);
        switch (room!.RoomType)
        {
            case RoomType.Event:
                if (NEventRoom.Instance is { } scene && Visible(scene)) Event(scene);
                break;
            case RoomType.RestSite:
                if (NRestSiteRoom.Instance is { } site && Visible(site)) Rest(site);
                break;
            case RoomType.Shop:
                if (NMerchantRoom.Instance is { } shop && Visible(shop)) Shop(shop);
                break;
            case RoomType.Treasure:
                if (game.CurrentRunNode?.GetNodeOrNull<NTreasureRoom>("RoomContainer/TreasureRoom") is { } chest && Visible(chest))
                    Treasure(chest);
                break;
            case RoomType.Monster or RoomType.Elite or RoomType.Boss:
                Click(NCombatRoom.Instance?.ProceedButton, "combat_proceed");
                break;
        }
    }

    private void Event(NEventRoom scene)
    {
        if (UiHelper.FindFirst<NAncientEventLayout>(scene) is { } ancient &&
            ancient.GetNodeOrNull<NButton>("%DialogueHitbox") is { } hitbox && Ready(hitbox))
        {
            // Several lines share the hitbox. The choice buttons already exist
            // underneath it, before the dialogue has made them interactive.
            if (++dialogueClicks > 50) throw new TimeoutException("Ancient dialogue did not finish");
            hitbox.ForceClick();
            log.Event("dialogue");
            return;
        }
        var options = UiHelper.FindAll<NEventOptionButton>(scene);
        options.RemoveAll(o => !Ready(o) || o.MouseFilter == Control.MouseFilterEnum.Ignore || o.Option.IsLocked);
        if (options.Count != 0)
        {
            // Some encounters let the player pay HP repeatedly. Prefer a safe
            // exit when available and don't repeat a click on a stale option.
            if (lastClick is NEventOptionButton previousOption && options.Contains(previousOption)) return;
            var safe = options.Where(o => o.Option.WillKillPlayer?.Invoke(player) != true).ToList();
            if (safe.Count != 0) options = safe;
            var choice = options.FirstOrDefault(o => o.Option.IsProceed) ?? options[random.NextInt(options.Count)];
            Click(choice, choice.Option.IsProceed ? "event_proceed" : "event_option", choice.Event.Id.Entry);
            return;
        }
        if (UiHelper.FindFirst<NFakeMerchant>(scene) is { } fake)
            Click(UiHelper.FindFirst<NProceedButton>(fake), "leave_fake_merchant");
    }

    private void Rest(NRestSiteRoom site)
    {
        var choices = UiHelper.FindAll<NRestSiteButton>(site);
        choices.RemoveAll(b => !Ready(b) || !b.Option.IsEnabled);
        if (choices.Count == 0)
        {
            if (upgradesBefore is int count && player.Deck.Cards.Sum(c => c.CurrentUpgradeLevel) > count)
            {
                upgraded = true;
                upgradesBefore = null;
                log.Event("smith_completed");
            }
            Click(site.ProceedButton, "rest_proceed");
        }
        else
        {
            var button = choices.FirstOrDefault(b => request.rest == "smith"
                ? b.Option is SmithRestSiteOption : b.Option is HealRestSiteOption) ?? choices[0];
            if (button.Option is SmithRestSiteOption && button != lastClick)
            {
                upgradesBefore = player.Deck.Cards.Sum(c => c.CurrentUpgradeLevel);
                WatchSelection();
            }
            Click(button, "rest_option", button.Option.GetType().Name);
        }
    }

    private void DetachPurchase()
    {
        if (pendingEntry != null)
        {
            pendingEntry.PurchaseCompleted -= Purchased;
            pendingEntry.PurchaseFailed -= PurchaseFailed;
            pendingEntry = null;
        }
        purchase = null;
    }

    private void Purchased(PurchaseStatus status, MerchantEntry entry)
    {
        if (status != PurchaseStatus.Success) { PurchaseFailed(status); return; }
        shopped = purchased = true;
        if (entry is MerchantCardRemovalEntry) removedCard = true;
        log.Event("purchase_completed", $"{entry.GetType().Name} gold={player.Gold}");
    }

    private void PurchaseFailed(PurchaseStatus status)
    {
        purchaseFailed = true;
        log.Event("purchase_failed", status.ToString());
    }

    private void Shop(NMerchantRoom shop)
    {
        if (!openedShop)
        {
            openedShop = Click(shop.MerchantButton, "open_shop");
            return;
        }
        var inventory = shop.Inventory;
        if (purchase != null)
        {
            if (!purchase.IsCompleted) return; // PC: selection task owns the whole purchase
            purchase.GetAwaiter().GetResult();
            if (purchaseFailed) throw new InvalidOperationException("Merchant rejected the purchase");
            if (cancellingRemoval)
            {
                if (shopped || !pendingEntry!.IsStocked) throw new InvalidOperationException("Removal consumed after cancel");
                cancellingRemoval = false;
                previewedRemoval = true;
                log.Event("removal_cancelled", $"gold={player.Gold}");
                reopenAt = Journal.Now() + 1_000_000_000;
            }
            else if (!shopped)
            {
                // Android returns a completed task after merely highlighting a
                // slot. Wait for the actual game event after pressing the check.
                Click(inventory.GetNodeOrNull<NConfirmButton>("AndroidMerchantConfirmButton"),
                    pendingEntry is MerchantCardRemovalEntry ? "confirm_deck_service" : "confirm_purchase");
                return;
            }
            DetachPurchase();
        }
        if (!inventory.IsOpen)
        {
            if (shopped) Click(shop.ProceedButton, "shop_proceed");
            return;
        }
        var back = UiHelper.FindFirst<NBackButton>(inventory);
        if (!Ready(back) || Journal.Now() < reopenAt) return;
        if (!shopped)
        {
            NMerchantSlot? slot = request.shop switch
            {
                "buy" => inventory.GetAllSlots().FirstOrDefault(s => s is NMerchantCard && Ready(s.Hitbox) &&
                    s.Entry.IsStocked && s.Entry.EnoughGold),
                "remove" or "preview-remove" => UiHelper.FindFirst<NMerchantCardRemoval>(inventory),
                _ => null
            };
            if (slot != null && slot.Entry.IsStocked && slot.Entry.EnoughGold)
            {
                if (!Ready(slot.Hitbox)) return;
                pendingEntry = slot.Entry;
                pendingEntry.PurchaseCompleted += Purchased;
                pendingEntry.PurchaseFailed += PurchaseFailed;
                if (slot is NMerchantCardRemoval) WatchSelection();
                log.Event(slot is NMerchantCardRemoval ? "open_deck_service" : "buy_card",
                    $"gold={player.Gold} cost={slot.Entry.Cost}");
                purchase = api.Purchase(slot);
                return;
            }
            shopped = true;
            log.Event("shop_skipped", request.shop == "leave" ? "leave" : "unavailable_or_unaffordable");
        }
        Click(back, "close_shop");
    }

    private void Treasure(NTreasureRoom scene)
    {
        if (!openedChest)
        {
            openedChest = Click(scene.GetNodeOrNull<NButton>("%Chest"), "open_chest");
            return;
        }
        var relic = UiHelper.FindAll<NTreasureRoomRelicHolder>(scene).FirstOrDefault(Ready);
        if (relic != null) Click(relic, "take_relic");
        else Click(scene.ProceedButton, "treasure_proceed");
    }
}
