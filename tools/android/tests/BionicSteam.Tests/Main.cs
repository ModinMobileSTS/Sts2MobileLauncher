using System.Reflection;
using System.Runtime.InteropServices;
using System.Runtime.Loader;
using Godot;
using HarmonyLib;
using MegaCrit.Sts2.Core.Entities.Multiplayer;
using MegaCrit.Sts2.Core.Multiplayer;
using MegaCrit.Sts2.Core.Multiplayer.Connection;
using MegaCrit.Sts2.Core.Multiplayer.Game;
using MegaCrit.Sts2.Core.Multiplayer.Serialization;
using MegaCrit.Sts2.Core.Platform;
using MegaCrit.Sts2.Core.Platform.Steam;

public partial class Main : Node
{
    public override async void _Ready()
    {
        try
        {
            var args = OS.GetCmdlineUserArgs();
            var context = AssemblyLoadContext.GetLoadContext(GetType().Assembly);
            context.Resolving += (loader, name) =>
            {
                var path = Path.Combine(args[0], name.Name + ".dll");
                return File.Exists(path) ? loader.LoadFromAssemblyPath(path) : null;
            };
            await MultiplayerTest.Run(context.LoadFromAssemblyPath(args[1]), args[2]);
            GD.Print("PASS: Steam multiplayer " + args[2] + " " + new FileInfo(args[1]).Directory.Name);
            GetTree().Quit();
        }
        catch (Exception ex)
        {
            GD.PrintErr(ex);
            GetTree().Quit(1);
        }
    }
}

// Godot inspects Node method signatures (including compiler-generated state
// machines) before _Ready has installed the per-target assembly resolver.
internal static class MultiplayerTest
{
    private const ulong Peer = 76561198000000002;
    private const string Fixture = "libsts2_steam.so";
    [DllImport(Fixture)] private static extern void open_fixture();
    [DllImport(Fixture)] private static extern void connection_event(int state, int size);
    [DllImport(Fixture)] private static extern void deliver_handshake();
    [DllImport(Fixture)] private static extern void queue_join(int id);
    [DllImport(Fixture)] private static extern int consume_join(int expected);
    [DllImport(Fixture)] private static extern int sts2_steam_publish_presence();
    [DllImport(Fixture)] private static extern void sts2_steam_clear_presence();
    [DllImport(Fixture)] private static extern int event_count(int which);
    [DllImport(Fixture)] private static extern int sts2_steam_network_status();
    public static async Task Run(Assembly compat, string mode)
    {
        var bridge = compat.GetType("STS2Mobile.Patches.BionicSteamMultiplayer", true);
        const BindingFlags flags = BindingFlags.NonPublic | BindingFlags.Static;
        bridge.GetMethod("InstallMenuHooks", flags).Invoke(null, new object[] {new Harmony("sts2.bionic.offline-tests")});
        var pump = bridge.GetMethod("Pump", flags).CreateDelegate<Action>();
        open_fixture();
        pump();
        Require(sts2_steam_network_status() == 1, "Authenticated game callbacks not enabled");
        await CheckFriends();
        CheckPresenceAndInviteCallbacks();
        if (mode == "transport") await CheckTransport(pump);
        bridge.GetMethod("Shutdown", flags).Invoke(null, null);
    }

    private static async Task CheckFriends()
    {
        Require(!SteamInitializer.Initialized && PlatformUtil.PrimaryPlatform == PlatformType.None,
            "Steam must not take over desktop services");
        Require(!PlatformUtil.SupportsInviteDialog(PlatformType.Steam), "No desktop overlay");
        var friends = await PlatformUtil.GetFriendsWithOpenLobbies(PlatformType.Steam);
        Require(friends.Single() == Peer && PlatformUtil.GetPlayerName(PlatformType.Steam, Peer) == "Peer",
            "The game must see the friend's STS2 lobby and name");
    }

    private static void CheckPresenceAndInviteCallbacks()
    {
        Require(sts2_steam_publish_presence() == 1 && event_count(6) == 1,
            "Steam game presence was not published");
        queue_join(333);
        Require(consume_join(333) == 1, "Game lobby invite callback was dropped");
        queue_join(337);
        Require(consume_join(337) == 1, "Rich-presence join callback was dropped");
        sts2_steam_clear_presence();
        Require(event_count(7) == 1, "Steam game presence was not cleared");
    }

    private static async Task CheckTransport(Action pump)
    {
        await MegaCrit.Sts2.Core.Modding.ModManager.Initialize(null, null, null);
        MegaCrit.Sts2.Core.Modding.AssemblyInfo.Init();
        MessageTypes.Initialize();
        var version = new PeerVersionInfo { version = "v0.115.0", idDatabaseHash = 123 };
        var host = new NetHostGameService(version);
        var opening = host.StartSteamHost(4);
        Require(sts2_steam_network_status() == 2 && !opening.IsCompleted, "Lobby not pending");
        pump();
        Require(await opening.WaitAsync(TimeSpan.FromSeconds(2)) == null && host.IsConnected &&
            host.Platform == PlatformType.Steam && host.NetId == 76561198000000001, "Steam host not ready");
        connection_event(1, 704);
        pump();
        Require(event_count(0) == 1, "Host failed to accept a valid lobby member");
        connection_event(3, 704);
        pump();
        Require(event_count(1) == 1 && host.ConnectedPeers.Count == 0, "Host skipped the original handshake");
        deliver_handshake();
        host.Update();
        Require(host.ConnectedPeers.Single().peerId == Peer && event_count(2) == 1, "Host handshake or message release failed");
        host.Disconnect(NetError.Quit, true);
        pump();

        var initializer = SteamClientConnectionInitializer.FromPlayer(Peer);
        var cancelled = new JoinFlow(new NetClientGameService(version), initializer);
        var attempt = cancelled.Begin(null);
        cancelled.CancelToken.Cancel();
        pump();
        try { await attempt.WaitAsync(TimeSpan.FromSeconds(2)); throw new Exception("Unexpected late join"); }
        catch (OperationCanceledException) { }
        Require(event_count(3) == 1 && event_count(4) == 2 && sts2_steam_network_status() == 1,
            "Cancelled late LobbyEnter must leave the lobby and allow retry");

        foreach (var remote in new[] { version, version with { idDatabaseHash = 321 },
            version with { version = "v0.114.0" }, version with { gameplayAffectingMods = new() { "other" } } })
        {
            var client = new NetClientGameService(remote);
            NetError? failure = null;
            client.ConnectionFailed += info => failure = info.GetReason();
            var connect = initializer.Connect(client, CancellationToken.None);
            pump();
            connection_event(3, 712);
            pump();
            Require(await connect.WaitAsync(TimeSpan.FromSeconds(2)) == null && !client.IsConnected,
                "P2P transport must not bypass handshake");
            deliver_handshake();
            client.Update();
            if (remote.gameplayAffectingMods != null)
                Require(!client.IsConnected && failure == NetError.ModMismatch, "Accepted different MODs");
            else if (remote.idDatabaseHash != version.idDatabaseHash || remote.version != version.version)
                Require(!client.IsConnected && failure == NetError.VersionMismatch, "Accepted incompatible version or ModelDb");
            else
                Require(client.IsConnected && client.HostNetId == Peer && event_count(1) == 2, "Client handshake failed");
            client.Disconnect(NetError.Quit, true);
        }
        Require(event_count(2) == 5 && event_count(4) == 6 && event_count(5) == 0, "Leaked message, lobby or callback");
    }

    private static void Require(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException(message);
    }
}
