using System.Runtime.Loader;
using Mono.Cecil;

if (args.Length is < 1 or > 2) throw new ArgumentException("Expected dotnet_bcl [dotnet_mono]");
const string desktop = "0Harmony, Version=2.4.2.0, Culture=neutral, PublicKeyToken=null";
// Emit fields with the actual desktop TypeRef scope, not C# source compiled
// against the Android libraries (which would bind directly to the target DLLs).
using var fixture = ModuleDefinition.CreateModule("DesktopConsumer", ModuleKind.Dll);
var scope = AssemblyNameReference.Parse(desktop);
fixture.AssemblyReferences.Add(scope);
var consumer = new TypeDefinition("Probe", "Consumer", TypeAttributes.Public, fixture.TypeSystem.Object);
fixture.Types.Add(consumer);
var probes = new (string Name, string Assembly)[] {
    ("MonoMod.Cil.ILContext", "MonoMod.Utils"),
    ("MonoMod.Cil.ILContext+Manipulator", "MonoMod.Utils"),
    ("MonoMod.Cil.ILCursor", "MonoMod.Utils"),
    ("MonoMod.Core.Platforms.PlatformTriple", "MonoMod.Core"),
    ("Mono.Cecil.ParameterDefinition", "Mono.Cecil"),
    ("Mono.Cecil.Cil.Instruction", "Mono.Cecil"),
    ("HarmonyLib.CodeInstruction", "0Harmony")
};
foreach (var (name, _) in probes)
{
    var parts = name.Split('+');
    var dot = parts[0].LastIndexOf('.');
    var type = new TypeReference(parts[0][..dot], parts[0][(dot + 1)..], fixture, scope);
    if (parts.Length == 2)
        type = new TypeReference("", parts[1], fixture, scope) { DeclaringType = type };
    consumer.Fields.Add(new FieldDefinition(name, FieldAttributes.Public, type));
}
using var image = new MemoryStream();
fixture.Write(image);
foreach (string view in args)
{
    var context = new AssemblyLoadContext(view, isCollectible: true);
    // Both views share Harmony and Cecil. Load only the selected MonoMod pair.
    foreach (var name in new[] { "Mono.Cecil", "MonoMod.Utils", "MonoMod.Core", "0Harmony" })
    {
        var path = Path.Combine(name.StartsWith("MonoMod.") ? view : args[0], name + ".dll");
        context.LoadFromAssemblyPath(Path.GetFullPath(path));
    }
    var harmony = context.Assemblies.Single(a => a.FullName == desktop);
    var forwarded = harmony.GetForwardedTypes(); // fails on unresolved targets, including other public API
    image.Position = 0;
    var loaded = context.LoadFromStream(image).GetType("Probe.Consumer", true)!;
    foreach (var (name, target) in probes)
    {
        var expected = context.Assemblies.Single(a => a.GetName().Name == target).GetType(name, true)!;
        if (loaded.GetField(name)!.FieldType != expected)
            throw new Exception($"Wrong type identity for {name} in {view}");
    }
    if (forwarded.Any(t => t.Namespace?.StartsWith("System.") == true))
        throw new Exception("Compiler support types leaked into Harmony");
    context.Unload();
    Console.WriteLine($"PASS desktop Harmony bindings: {view}");
}
