using System.Reflection.Metadata;
using System.Reflection.Metadata.Ecma335;
using System.Reflection.PortableExecutable;
using System.Runtime.Loader;

if (args.Length < 2)
{
    Console.Error.WriteLine("Usage: dotnet run --project check -- Sts2AutoPlay.dll GAME_REFERENCE_DIR [...]");
    return 2;
}

// Resolve the compiled mod's exact TypeRef/MemberRef signatures with each PC
// assembly pair in isolation. Use trusted local inputs: .NET can run module
// initializers on load. No engine or gameplay objects are created.
string path = Path.GetFullPath(args[0]);
using var pe = new PEReader(File.OpenRead(path));
MetadataReader metadata = pe.GetMetadataReader();
var gameTypes = new HashSet<TypeReferenceHandle>();
foreach (var handle in metadata.TypeReferences)
{
    var scope = metadata.GetTypeReference(handle).ResolutionScope;
    while (scope.Kind == HandleKind.TypeReference)
        scope = metadata.GetTypeReference((TypeReferenceHandle)scope).ResolutionScope;
    if (scope.Kind == HandleKind.AssemblyReference &&
        metadata.GetString(metadata.GetAssemblyReference((AssemblyReferenceHandle)scope).Name) is "sts2" or "GodotSharp")
        gameTypes.Add(handle);
}
var members = metadata.MemberReferences.Where(handle =>
{
    var type = metadata.GetMemberReference(handle).Parent;
    return type.Kind == HandleKind.TypeReference && gameTypes.Contains((TypeReferenceHandle)type);
}).ToArray();
int failures = 0;
foreach (string arg in args.Skip(1))
{
    string root = Path.GetFullPath(arg);
    var context = new AssemblyLoadContext(null, isCollectible: true);
    context.Resolving += (loader, assembly) =>
    {
        string dependency = Path.Combine(root, assembly.Name + ".dll");
        return File.Exists(dependency) ? loader.LoadFromAssemblyPath(dependency) : null;
    };
    try
    {
        context.LoadFromAssemblyPath(Path.Combine(root, "GodotSharp.dll"));
        context.LoadFromAssemblyPath(Path.Combine(root, "sts2.dll"));
        var driver = context.LoadFromAssemblyPath(path);
        var module = driver.ManifestModule;
        foreach (var type in gameTypes) module.ResolveType(MetadataTokens.GetToken(type));
        foreach (var member in members) module.ResolveMember(MetadataTokens.GetToken(member));
        // Exercise the same reflection bindings as the driver, without creating gameplay objects.
        Activator.CreateInstance(driver.GetType("Sts2AutoPlay.GameApi", true)!, nonPublic: true);
        Console.WriteLine($"PASS {arg}: {gameTypes.Count} types, {members.Length} members and runtime bindings");
    }
    catch (Exception error)
    {
        Console.Error.WriteLine($"FAIL {arg}: {error.GetBaseException().Message}");
        failures++;
    }
    finally { context.Unload(); }
}
return failures == 0 ? 0 : 1;
