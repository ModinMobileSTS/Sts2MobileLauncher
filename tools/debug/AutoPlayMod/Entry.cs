using System.Runtime.InteropServices;
using System.Text.Json;
using Godot;
using MegaCrit.Sts2.Core.Modding;
using Environment = System.Environment;
using File = System.IO.File;
using FileAccess = System.IO.FileAccess;

namespace Sts2AutoPlay;

// No hooks, writes to game settings, or game API dependencies at load time.
[ModInitializer(nameof(Initialize))]
public static class Entry
{
    public static void Initialize()
    {
        string? home = Environment.GetEnvironmentVariable("HOME");
        if (home == null || !home.EndsWith("/files", StringComparison.Ordinal)) return;
        string pending = Path.Combine(home, "automation/autoplay-request.json");
        if (!File.Exists(pending)) return;
        try
        {
            // Claim before parsing: even a bad request must not arm a later launch.
            Request.NoLink(Path.Combine(home, "automation"));
            Request.NoLink(pending);
            string claimed = pending + ".claimed";
            File.Move(pending, claimed, true);
            Request request;
            try
            {
                using var input = File.OpenRead(claimed);
                request = JsonSerializer.Deserialize<Request>(input) ?? throw new InvalidDataException("Empty request");
            }
            finally { File.Delete(claimed); }
            var log = new Journal(home, request);
            Callable.From(() => { _ = Run(home, request, log); }).CallDeferred();
        }
        catch (Exception e) { GD.PrintErr($"Sts2AutoPlay request rejected: {e}"); }
    }

    private static async Task Run(string home, Request request, Journal log)
    {
        using (log)
        {
            try
            {
                request.Validate(home);
                using var driver = new Driver(request, log);
                string result = await driver.Play(home);
                log.Finish(result);
            }
            catch (Exception e)
            {
                var cause = e.GetBaseException();
                var code = cause switch
                {
                    MissingMemberException or TypeLoadException or NotSupportedException => "unsupported_api",
                    TimeoutException => "stalled",
                    _ => "failed"
                };
                GD.PrintErr($"Sts2AutoPlay {code}: {e}");
                log.Finish(code, $"{cause.GetType().Name}: {cause.Message}");
            }
        }
    }
}

internal sealed record Request(string run_id, string package, string profile_id, string payload_version,
    string character, string seed, long expires_unix, string goal, int floor, string shop, string rest, string reward)
{
    internal static void RequireId(string id)
    {
        if (string.IsNullOrEmpty(id) || id is "." or ".." ||
            id.Any(c => !char.IsAsciiLetterOrDigit(c) && c is not ('_' or '-' or '.')))
            throw new InvalidDataException("Invalid path component in request");
    }

    internal static void NoLink(string path)
    {
        if ((File.GetAttributes(path) & FileAttributes.ReparsePoint) != 0)
            throw new InvalidDataException("Refusing a symlink in the automation or profile path");
    }

    internal void Validate(string home)
    {
        RequireId(profile_id);
        RequireId(package);
        if (DateTimeOffset.UtcNow.ToUnixTimeSeconds() >= expires_unix) throw new InvalidDataException("Expired request");
        if (goal is not ("full" or "first-fight" or "floor" or "card-screens" or "first-shop" or "first-upgrade") ||
            (goal == "floor" ? floor <= 0 : floor != 0) || shop is not ("buy" or "leave" or "remove" or "preview-remove") ||
            rest is not ("heal" or "smith") || reward is not ("first" or "last") || string.IsNullOrWhiteSpace(character) ||
            seed is not { Length: >= 1 and <= 13 } || seed.Any(c => !char.IsAsciiLetterUpper(c) && !char.IsAsciiDigit(c)))
            throw new InvalidDataException("Invalid goal, character or seed");
        if (!(home.StartsWith("/data/user/", StringComparison.Ordinal) || home.StartsWith("/data/data/", StringComparison.Ordinal)) ||
            !home.EndsWith($"/{package}/files", StringComparison.Ordinal) || Path.GetFullPath(home) != home ||
            File.ReadAllText("/proc/self/cmdline").Split('\0')[0].Split(':')[0] != package)
            throw new InvalidDataException("Package mismatch");

        string profile = $"{home}/instances/{profile_id}", account = $"{profile}/default/1";
        using var doc = JsonDocument.Parse(File.ReadAllText($"{home}/launcher/selected_instance.json"));
        var config = doc.RootElement;
        void Check(string key, string expected)
        {
            if (string.IsNullOrEmpty(expected) || config.GetProperty(key).GetString() != expected)
                throw new InvalidDataException($"Selected instance mismatch: {key}");
        }
        Check("profile_id", profile_id);
        Check("data_dir", home);
        Check("payload_version", payload_version);
        Check("save_mode", "isolated");
        Check("mods_mode", "isolated");
        Check("selected_mods_dir", $"{profile}/mods");
        Check("selected_account_root", account);
        Check("selected_settings_path", $"{account}/settings.save");
        NoLink($"{home}/instances");
        NoLink(profile);
        NoLink($"{profile}/mods");
        NoLink($"{profile}/default");
        NoLink(account);
        foreach (string item in Directory.EnumerateFileSystemEntries(account, "*", SearchOption.AllDirectories))
        {
            NoLink(item);
            if (Path.GetFileName(item).StartsWith("current_run", StringComparison.OrdinalIgnoreCase))
                throw new InvalidDataException("Refusing an account with an existing run");
        }
    }
}

internal sealed class Journal : IDisposable
{
    [StructLayout(LayoutKind.Sequential)]
    private struct Timespec { public long Seconds, Nanos; }
    [DllImport("libc.so")]
    private static extern int clock_gettime(int clock, out Timespec time);
    internal static long Now()
    {
        if (clock_gettime(7, out var t) != 0) throw new InvalidOperationException("CLOCK_BOOTTIME unavailable");
        return t.Seconds * 1_000_000_000 + t.Nanos;
    }

    private readonly Request request;
    private readonly string state;
    private readonly StreamWriter actions;
    private int progress, heartbeat;
    private long lastWrite;
    private long advanced = Now();
    private (long Time, string Card)? completion;
    internal int Act, Floor, Turn, Cards;
    internal string Phase = "startup";
    internal string Character;

    internal Journal(string home, Request request)
    {
        this.request = request;
        Character = request.character;
        Request.RequireId(request.run_id);
        string runs = $"{home}/automation/runs", dir = $"{runs}/{request.run_id}";
        Request.NoLink($"{home}/automation");
        Directory.CreateDirectory(runs);
        Request.NoLink(runs);
        Directory.CreateDirectory(dir);
        Request.NoLink(dir);
        state = $"{dir}/state.json";
        if (File.Exists(state)) throw new InvalidDataException("Duplicate run_id");
        actions = new StreamWriter(new FileStream($"{dir}/actions.jsonl", FileMode.CreateNew, FileAccess.Write, FileShare.Read));
        Write("starting");
    }

    // Capture timing only in the game callback. Publish before later markers,
    // even when the callback ran inside a click or a synchronous TryManualPlay.
    internal void MarkPlayed(string card) => completion = (Now(), card);

    private void FlushPlayed()
    {
        if (completion is not { } play) return;
        completion = null;
        Cards++;
        Event("card_played", card: play.Card, ns: play.Time);
    }

    internal void Event(string action, string? detail = null, string? card = null, bool advance = true, long? ns = null,
        string? terminal = null)
    {
        long now = ns ?? Now();
        if (completion is { } play && play.Time < now) FlushPlayed();
        if (advance) { progress++; advanced = now; }
        actions.WriteLine(JsonSerializer.Serialize(new {
            request.run_id, elapsed_ns = now, action, detail, card, phase = Phase, progress, heartbeat,
            status = terminal ?? (Phase == "startup" ? "starting" : "playing"),
            act = Act, floor = Floor, turn = Turn, cards_played = Cards, character = Character, request.seed
        }));
    }

    internal void Poll()
    {
        FlushPlayed();
        long now = Now();
        if (now - advanced > (Phase == "startup" ? 300L : 120L) * 1_000_000_000)
            throw new TimeoutException($"No progress during {Phase}");
        if (now - lastWrite >= 2_000_000_000) Write(Phase == "startup" ? "starting" : "playing");
    }

    internal void Finish(string status, string? error = null)
    {
        FlushPlayed();
        Event(status, error, advance: false, terminal: status);
        Write(status, error);
    }

    private void Write(string status, string? error = null)
    {
        actions.Flush();
        lastWrite = Now();
        var snapshot = new {
            request.run_id, status, phase = Phase, progress, heartbeat = ++heartbeat,
            act = Act, floor = Floor, turn = Turn, cards_played = Cards, character = Character,
            request.seed, elapsed_ns = lastWrite, error
        };
        using (var output = new FileStream(state + ".tmp", FileMode.CreateNew, FileAccess.Write, FileShare.None))
            JsonSerializer.Serialize(output, snapshot);
        File.Move(state + ".tmp", state, true);
    }

    public void Dispose() => actions.Dispose();
}
