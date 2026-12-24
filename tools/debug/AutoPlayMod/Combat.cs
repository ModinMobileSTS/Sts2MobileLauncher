using Godot;
using MegaCrit.Sts2.Core.Combat;
using MegaCrit.Sts2.Core.Commands;
using MegaCrit.Sts2.Core.Entities.Cards;
using MegaCrit.Sts2.Core.Entities.Creatures;
using MegaCrit.Sts2.Core.Models;
using MegaCrit.Sts2.Core.Nodes.Cards.Holders;
using MegaCrit.Sts2.Core.Nodes.Combat;
using MegaCrit.Sts2.Core.Nodes.CommonUi;

namespace Sts2AutoPlay;

internal sealed partial class Driver
{
    private CombatState? fight;
    private int ended = -1;
    private CardModel? pending;
    // A play can complete synchronously inside a nested UI selection.
    private void Played()
    {
        log.MarkPlayed(pending!.Id.Entry);
        ClearPending();
    }

    private void ClearPending()
    {
        if (pending == null) return;
        pending.Played -= Played;
        pending = null;
    }

    private void ObserveCombat()
    {
        var current = combat.IsInProgress ? combat.DebugOnlyGetState() : null;
        if (fight == current) return;
        if (fight != null)
        {
            ClearPending();
            log.Event("combat_ended");
        }
        fight = current;
        if (fight == null) return;
        ended = -1;
        log.Turn = 0;
        log.Phase = "combat";
        log.Event("combat_started");
    }

    private void Combat()
    {
        var state = player.PlayerCombatState;
        if (fight == null || state == null || !player.Creature.IsAlive) return;
        log.Phase = "combat";
        // A choice can be blocking the very action we're waiting for. Service
        // the filtered hand and the overlay stack before testing queue idleness.
        if (NPlayerHand.Instance is { IsInCardSelection: true } hand)
        {
            if (hand.GetNodeOrNull<NConfirmButton>("%SelectModeConfirmButton") is { } confirm && Ready(confirm))
            {
                confirm.ForceClick(); // consecutive choices reuse this same button
                log.Event("confirm_hand");
                return;
            }
            foreach (var holder in hand.ActiveHolders)
            {
                if (!Visible(holder) || holder.CardModel is not { } card || !Ready(holder.Hitbox)) continue;
                string id = card.Id.Entry;
                holder.EmitSignal(NCardHolder.SignalName.Pressed, holder);
                if (!hand.ActiveHolders.Contains(holder)) log.Event("select_hand", card: id);
                return;
            }
            return;
        }
        if (combat.IsPaused || combat.IsOverOrEnding || combat.PlayerActionsDisabled ||
            !api.CanAct(combat, state) || !combat.IsPartOfPlayerTurn(player) || combat.IsPlayerReadyToEndTurn(player) ||
            run.ActionExecutor.IsRunning || run.ActionExecutor.IsPaused || !run.ActionQueueSet.IsEmpty) return;
        int turn = api.Turn(fight, state);
        if (turn == ended) return;
        if (log.Turn != turn)
        {
            log.Turn = turn;
            log.Event("turn_started");
        }
        // An action can be cancelled after TryManualPlay accepted it. Once the
        // queue has drained without Played, rescan rather than counting a play.
        if (pending != null)
        {
            log.Event("play_cancelled", card: pending.Id.Entry, advance: false);
            ClearPending();
        }
        IReadOnlyList<Creature>? enemies = null;
        foreach (var card in state.Hand.Cards)
        {
            Creature? target = null;
            if (card.TargetType == TargetType.AnyEnemy)
            {
                enemies ??= fight.HittableEnemies;
                foreach (var enemy in enemies)
                {
                    if (!card.CanPlayTargeting(enemy)) continue;
                    target = enemy;
                    break;
                }
                if (target == null) continue;
            }
            // AnyAlly requires another living player, never a pet or oneself.
            else if (card.TargetType == TargetType.AnyAlly || !card.CanPlayTargeting(null)) continue;

            pending = card;
            card.Played += Played;
            long started = Journal.Now();
            bool queued = card.TryManualPlay(target);
            log.Event("try_play", card: card.Id.Entry, advance: false, ns: started);
            if (!queued) throw new InvalidOperationException($"Manual play rejected: {card.Id.Entry}");
            return;
        }
        ended = turn;
        PlayerCmd.EndTurn(player, canBackOut: false);
        log.Event("end_turn");
    }
}
