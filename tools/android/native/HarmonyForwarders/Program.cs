using System.Security.Cryptography;
using Mono.Cecil;

if (args.Length != 2 || Path.GetFullPath(args[0]) == Path.GetFullPath(args[1]))
    throw new ArgumentException("Expected separate reference and staged BCL directories");

string Verified(string name, string expected)
{
    var path = Path.Combine(args[0], name + ".dll");
    using var input = File.OpenRead(path);
    if (!Convert.ToHexString(SHA256.HashData(input)).Equals(expected, StringComparison.OrdinalIgnoreCase))
        throw new InvalidDataException($"Unsupported Android reference: {name}");
    return path;
}

// The desktop assembly merges these dependencies. Keep Android's original
// AssemblyRefs so the same forwarders bind to the selected VM's detour backend.
var source = Verified("0Harmony", "8006f58a38ba1797de51fe263d4008b719e834e88ae5e2d5ae43f972ec83b69c");
using var resolver = new DefaultAssemblyResolver();
resolver.AddSearchDirectory(args[0]);
using var harmony = ModuleDefinition.ReadModule(source, new ReaderParameters { AssemblyResolver = resolver });
void Forward(string name, string expected)
{
    using var dependency = ModuleDefinition.ReadModule(Verified(name, expected));
    var scope = harmony.AssemblyReferences.Single(r => r.FullName == dependency.Assembly.Name.FullName);
    // The CLR also looks up nested TypeRefs (e.g. ILContext.Manipulator)
    // in ExportedType. Their implementation is the enclosing export row.
    void Export(TypeDefinition type, ExportedType? parent)
    {
        var row = new ExportedType(type.Namespace, type.Name, harmony, scope) {
            DeclaringType = parent, Attributes = parent == null ? TypeAttributes.Forwarder : 0
        };
        harmony.ExportedTypes.Add(row);
        foreach (var nested in type.NestedTypes)
            if (nested.IsNestedPublic) Export(nested, row);
    }
    foreach (var type in dependency.Types)
        if (type.IsPublic && type.Namespace.StartsWith("Mono", StringComparison.Ordinal)) Export(type, null);
}
Forward("Mono.Cecil", "831dca77470d85cb6ffbea3072daa7a3df5b7c9fcfd9c3f43674a9be99d4bfcf");
Forward("MonoMod.Utils", "e085299936748e22cb8575c5522780fc22e8253d5e483d270473b0a69538b593");
Forward("MonoMod.Core", "322761a5959685e9d65e634193a8074c161fe65d36569df50708ba73e0c0896e");
harmony.Write(Path.Combine(args[1], "0Harmony.dll"), new WriterParameters { DeterministicMvid = true });
// The pinned template's PDB does not match even the original DLL.
File.Delete(Path.Combine(args[1], "0Harmony.pdb"));
Console.WriteLine($"Staged Harmony with {harmony.ExportedTypes.Count} desktop type forwarders");
