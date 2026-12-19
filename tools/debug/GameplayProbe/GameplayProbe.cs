using System.Reflection;
using System.Runtime.InteropServices;
using System.Text.Json;
using Godot;
using MegaCrit.Sts2.Core.AutoSlay;
using MegaCrit.Sts2.Core.AutoSlay.Handlers;
using MegaCrit.Sts2.Core.AutoSlay.Helpers;
using MegaCrit.Sts2.Core.Combat;
using MegaCrit.Sts2.Core.Commands;
using MegaCrit.Sts2.Core.Context;
using MegaCrit.Sts2.Core.Entities.Cards;
using MegaCrit.Sts2.Core.Modding;
using MegaCrit.Sts2.Core.Nodes;
using MegaCrit.Sts2.Core.Random;
using MegaCrit.Sts2.Core.Rooms;
using MegaCrit.Sts2.Core.Runs;
using MegaCrit.Sts2.Core.Saves;
using File = System.IO.File;
using Environment = System.Environment;

// v0.115.0 only. This test MOD is built separately, never included in the APK or compat pack.
[ModInitializer(nameof(Initialize))]
public sealed class GameplayProbe : IRoomHandler
{
    private static readonly RoomType[] CombatRooms = [RoomType.Monster, RoomType.Elite, RoomType.Boss];
    public RoomType[] HandledTypes => CombatRooms;
    public TimeSpan Timeout => TimeSpan.FromMinutes(2);
    private int fights;
    private int cards;
    private static readonly long[] Frames = new long[24000];
    private static (long Bytes, ulong Draws)[]? counters;
    private static int frameCount;

    private static void Submitted()
    {
        if (frameCount >= Frames.Length) return;
        Frames[frameCount] = Ns(7);
        if (counters != null)
            counters[frameCount] = (GC.GetAllocatedBytesForCurrentThread(),
                RenderingServer.GetRenderingInfo(RenderingServer.RenderingInfo.TotalDrawCallsInFrame));
        frameCount++;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Timespec { public long Seconds, Nanos; }
    [DllImport("libc.so")]
    private static extern int clock_gettime(int clock, out Timespec time);

    [DllImport("libandroid.so")]
    private static extern void ATrace_beginSection(string section);
    [DllImport("libandroid.so")]
    private static extern void ATrace_endSection();

    // Only the synchronous call, not the action queue, animation or save it may start.
    private readonly struct ActionTrace : IDisposable
    {
        public ActionTrace(string name)
        {
            if (counters != null) ATrace_beginSection(name);
        }
        public void Dispose()
        {
            if (counters != null) ATrace_endSection();
        }
    }

    private static long Ns(int clock)
    {
        if (clock_gettime(clock, out var t) != 0) throw new InvalidOperationException("clock_gettime failed");
        return t.Seconds * 1_000_000_000 + t.Nanos;
    }

    // Perfetto uses BOOTTIME, SurfaceFlinger --latency uses MONOTONIC. Even the
    // non-collecting GetTotalMemory walks the Mono heap; sample RSS externally.
    private static void Mark(string message) => GD.Print($"PERFPROBE {Ns(7)} cpu={Ns(2)} {message} fpsCap={Engine.MaxFps} mono={Ns(1)} gc={GC.CollectionCount(0)}/{GC.CollectionCount(2)} vram={RenderingServer.GetRenderingInfo(RenderingServer.RenderingInfo.VideoMemUsed)}");

    public static void Initialize()
    {
        var home = Environment.GetEnvironmentVariable("HOME");
        if (home == null || !home.EndsWith("/com.megacrit.sts2re.perf/files", StringComparison.Ordinal)) return;
        string arm = Path.Combine(home, "automation/gameplay-probe.once");
        if (!File.Exists(arm)) return;
        string[] request = File.ReadAllLines(arm);
        File.Delete(arm);
        string expected = request.FirstOrDefault()?.Trim() ?? "";
        if (request is [_, "frames"]) counters = new (long, ulong)[Frames.Length];
        using var doc = JsonDocument.Parse(File.ReadAllText(Path.Combine(home, "launcher/selected_instance.json")));
        var context = doc.RootElement;
        if (expected.Length == 0 || context.GetProperty("profile_id").GetString() != expected ||
            context.GetProperty("payload_version").GetString() != "v0.115.0" ||
            context.GetProperty("compat_target_id").GetString() != "v0.115.0" ||
            context.GetProperty("save_mode").GetString() != "isolated" || context.GetProperty("mods_mode").GetString() != "isolated")
            throw new InvalidOperationException("Gameplay probe requires an isolated test profile");
        var account = context.GetProperty("selected_account_root").GetString()!;
        if (Directory.EnumerateFiles(account, "current_run*.save", SearchOption.AllDirectories).Any())
            throw new InvalidOperationException("Refusing to abandon an existing run");
        Callable.From(() => { _ = StartAsync(); }).CallDeferred();
    }

    private static async Task StartAsync()
    {
        try
        {
            var game = NGame.Instance!;
            await game.GameStartupComplete;
            if (!SaveManager.Instance.SettingsSave.SeenEaDisclaimer)
                throw new InvalidOperationException("Dismiss the early access dialog in the test profile first");
            // A wall-clock delay can run out before even the first deferred UI frame.
            // Wait for both the game loader and the compat screen to drain.
            int quietFrames = 0;
            var tree = game.GetTree();
            ulong deadline = Time.GetTicksMsec() + 120_000;
            while (quietFrames < 12)
            {
                await game.ToSignal(tree, SceneTree.SignalName.ProcessFrame);
                if (Time.GetTicksMsec() > deadline) throw new TimeoutException("Startup loaders still active");
                quietFrames = game.MainMenu == null || NAssetLoader.Instance.IsProcessing() ||
                    game.MainMenu.GetNodeOrNull<Node>("AndroidDeferredPreloadScreen") != null ? 0 : quietFrames + 1;
            }
            RenderingServer.FramePostDraw += Submitted;
            Mark("menu");
            await Task.Delay(12000);
            var driver = new AutoSlayer();
            // Substitute this instance's combat decision maker, not a global patch. The CI
            // handler grants 999 plating/regen, adds strength and uses free AutoPlay.
            var handlers = (Dictionary<RoomType, IRoomHandler>)typeof(AutoSlayer)
                .GetField("_roomHandlers", BindingFlags.Instance | BindingFlags.NonPublic)!.GetValue(driver)!;
            var combat = new GameplayProbe();
            foreach (var type in CombatRooms) handlers[type] = combat;
            RunManager.Instance.RoomEntered += () => {
                var state = RunManager.Instance.DebugOnlyGetState();
                Mark($"room floor={state?.TotalFloor} type={state?.CurrentRoom?.RoomType}");
            };
            var speed = SaveManager.Instance.PrefsSave.FastMode;
            Mark("begin");
            using (new ActionTrace("sts2.start_run")) driver.Start("1", "standard");
            SaveManager.Instance.PrefsSave.FastMode = speed;
        }
        catch (Exception error) { GD.PrintErr($"PERFPROBE startup failed: {error}"); }
    }

    public async Task HandleAsync(Rng random, CancellationToken ct)
    {
        var run = RunManager.Instance;
        var combat = CombatManager.Instance;
        var player = LocalContext.GetMe(run.DebugOnlyGetState()!)!;
        while (!combat.IsInProgress) await Task.Delay(100, ct);
        Mark($"fight index={++fights}");
        int ended = -1;
        while (combat.IsInProgress)
        {
            await Task.Delay(250, ct);
            var state = player.PlayerCombatState;
            if (!combat.IsInProgress || combat.PlayerActionsDisabled || run.ActionExecutor.IsRunning ||
                state == null || state.Phase != PlayerTurnPhase.Play || state.TurnNumber == ended) continue;
            Watchdog.Current?.Reset("playing hand");
            var enemy = player.Creature.CombatState!.HittableEnemies.FirstOrDefault();
            if (enemy == null) continue;
            var card = state.Hand.Cards.Where(c => c.CanPlayTargeting(c.TargetType == TargetType.AnyEnemy ? enemy : null))
                .MaxBy(c => c.Type == CardType.Attack ? 1 : 0);
            if (card == null)
            {
                ended = state.TurnNumber;
                using (new ActionTrace("sts2.end_turn")) PlayerCmd.EndTurn(player, canBackOut: false);
            }
            else
            {
                bool played;
                using (new ActionTrace("sts2.try_play"))
                    played = card.TryManualPlay(card.TargetType == TargetType.AnyEnemy ? enemy : null);
                if (!played) continue;
                Mark($"card n={++cards} id={card.Id.Entry} turn={state.TurnNumber}");
                await Task.Delay(350, ct);
            }
        }
        Mark($"endfight index={fights} cards={cards} alive={player.Creature.IsAlive}");
        if (fights == 2 && cards > 0 && player.Creature.IsAlive)
        {
            Mark("complete");
            RenderingServer.FramePostDraw -= Submitted;
            if (frameCount == Frames.Length) throw new InvalidOperationException("Frame timestamp buffer exhausted");
            var output = Path.Combine(Environment.GetEnvironmentVariable("HOME")!, "automation");
            File.WriteAllLines(Path.Combine(output, "submits.txt"), Frames.Take(frameCount).Select(t => t.ToString()));
            if (counters != null)
            {
                using var writer = File.CreateText(Path.Combine(output, "frame-counters.txt"));
                for (int i = 0; i < frameCount; i++)
                    writer.WriteLine($"{Frames[i]} {counters[i].Bytes} {counters[i].Draws}");
            }
            await Task.Delay(3000, ct);
            NGame.Instance!.GetTree().Quit();
        }
    }
}
