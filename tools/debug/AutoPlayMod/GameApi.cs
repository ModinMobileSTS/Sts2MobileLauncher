using System.Reflection;
using MegaCrit.Sts2.Core.Combat;
using MegaCrit.Sts2.Core.Entities.Cards;
using MegaCrit.Sts2.Core.Entities.Players;
using MegaCrit.Sts2.Core.Map;
using MegaCrit.Sts2.Core.Multiplayer.Game;
using MegaCrit.Sts2.Core.Nodes;
using MegaCrit.Sts2.Core.Nodes.Screens.Shops;
using MegaCrit.Sts2.Core.Random;
using MegaCrit.Sts2.Core.Runs;

namespace Sts2AutoPlay;

// Keep newer game types out of signatures and fields. Bind the varying contracts
// once at startup, including in the offline checker, not per card or per frame.
internal sealed class GameApi
{
    internal readonly Func<NGame, Task>? Startup = Getter<NGame, Task>("GameStartupComplete");
    internal readonly Func<RunManager, bool>? ChangingRooms = Getter<RunManager, bool>("IsChangingRooms");
    internal readonly Func<RunManager, bool>? Paused = Getter<RunManager, bool>("IsPaused");
    internal readonly Func<NMerchantSlot, Task> Purchase;
    internal readonly Func<CombatManager, PlayerCombatState, bool> CanAct;
    internal readonly Func<CombatState, PlayerCombatState, int> Turn;
    private readonly ConstructorInfo rng;
    private readonly bool legacySeed;

    internal GameApi()
    {
        CheckEnum(GameMode.Standard, "Standard");
        CheckEnum(NetGameType.Singleplayer, "Singleplayer");
        CheckEnum(MapPointState.Travelable, "Travelable");
        CheckEnum(TargetType.AnyEnemy, "AnyEnemy");
        CheckEnum(TargetType.AnyAlly, "AnyAlly");
        const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic;
        var click = typeof(NMerchantSlot).GetMethod("OnSelected", flags, Type.EmptyTypes) ??
            typeof(NMerchantSlot).GetMethod("OnReleased", flags, Type.EmptyTypes);
        if (click?.ReturnType != typeof(Task)) throw new NotSupportedException("Unknown merchant selection API");
        Purchase = click.CreateDelegate<Func<NMerchantSlot, Task>>();

        var modern = typeof(Rng).GetConstructor([typeof(ulong)]);
        legacySeed = modern == null;
        rng = modern ?? typeof(Rng).GetConstructor([typeof(uint), typeof(int)]) ??
            throw new NotSupportedException("Unknown Rng constructor");
        var phase = typeof(PlayerCombatState).GetProperty("Phase");
        var turn = Getter<PlayerCombatState, int>("TurnNumber");
        if (phase?.PropertyType is { IsEnum: true } type && turn != null && Enum.TryParse(type, "Play", out object? play))
        {
            CanAct = (_, player) => play.Equals(phase.GetValue(player));
            Turn = (_, player) => turn(player);
        }
        else if (phase == null && turn == null && Getter<CombatManager, bool>("IsPlayPhase") is { } isPlay)
        {
            CanAct = (combat, _) => isPlay(combat);
            Turn = (combat, _) => combat.RoundNumber;
        }
        else throw new NotSupportedException("Unknown player turn API");
    }

    internal Rng Decisions(string seed)
    {
        // Independent of game RNG and randomized process-local string hashes.
        uint hash = 2166136261;
        foreach (char c in seed) hash = unchecked((hash ^ c) * 16777619);
        return (Rng)rng.Invoke(legacySeed ? [hash, 0] : [(ulong)hash]);
    }

    private static Func<T, TResult>? Getter<T, TResult>(string name)
    {
        var property = typeof(T).GetProperty(name);
        if (property == null) return null;
        if (property.PropertyType != typeof(TResult) || property.GetMethod is not { IsStatic: false } method)
            throw new NotSupportedException($"Unexpected {typeof(T).Name}.{name}");
        return method.CreateDelegate<Func<T, TResult>>();
    }

    private static void CheckEnum<T>(T value, string name) where T : struct, Enum
    {
        if (Enum.GetName(value) != name) throw new NotSupportedException($"Unexpected {typeof(T).Name}.{name}");
    }
}
