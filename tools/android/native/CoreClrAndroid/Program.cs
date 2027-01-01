// Adapt only the pinned MonoMod.Core net11.0 build. Keep the upstream Core110
// JIT implementation, native ABI, allocator and tiered-recompilation handling.
using Mono.Cecil;
using Mono.Cecil.Cil;
using System.Security.Cryptography;
using static Mono.Cecil.Cil.OpCodes;

var x64 = args is [_, _, "--x86_64"];
if ((!x64 && args.Length != 2) || Convert.ToHexString(SHA256.HashData(File.ReadAllBytes(args[0]))) !=
    "005F125DB5B1F2751CD1CE942EA159C2BD5BAA8CB803C31DCAA9D63AC1247704")
    throw new InvalidDataException("Expected MonoMod.Core 1.4.0-prerelease.4 net11.0");
using var module = ModuleDefinition.ReadModule(args[0]);
var system = module.GetType("MonoMod.Core.Platforms.Systems.LinuxSystem");
var triple = module.GetType("MonoMod.Core.Platforms.PlatformTriple");
var unix = module.GetType("MonoMod.Core.Interop.Unix");
var os = module.GetMemberReferences().OfType<MethodReference>().Single(m =>
    m.DeclaringType.FullName == "MonoMod.Utils.PlatformDetection" && m.Name == "get_OS");
const int android = 0x29; // OSKind.Android (Linux + subtype 1)

// Keep the PC MOD reflection/binary contract. Optional parameters still count
// in metadata; a MethodBase-only lookup cannot bind the runtime-variant API.
foreach (var name in new[] { "TryDisableInlining", "Compile", "GetNativeMethodBody" })
{
    var target = triple.Methods.Single(m => m.Name == name && m.IsPublic && !m.IsStatic
        && m.Parameters.Count == 2 && m.Parameters[0].ParameterType.FullName == "System.Reflection.MethodBase"
        && m.Parameters[1].ParameterType.FullName == "System.RuntimeMethodHandle" && m.Parameters[1].IsOptional);
    var overload = new MethodDefinition(name, MethodAttributes.Public | MethodAttributes.HideBySig, target.ReturnType);
    overload.Parameters.Add(new ParameterDefinition("method", ParameterAttributes.None, target.Parameters[0].ParameterType));
    // The zero-initialized handle selects exactly the upstream default variant.
    overload.Body.InitLocals = true;
    overload.Body.Variables.Add(new VariableDefinition(target.Parameters[1].ParameterType));
    var il = overload.Body.GetILProcessor();
    il.Emit(Ldarg_0);
    il.Emit(Ldarg_1);
    il.Emit(Ldloc_0);
    il.Emit(Call, target);
    il.Emit(Ret);
    triple.Methods.Add(overload);
}

// Preserve the desktop path for exercising this exact assembly in host tests.
void OnAndroid(MethodDefinition method, params Instruction[] body)
{
    var il = method.Body.GetILProcessor();
    var first = method.Body.Instructions[0];
    il.InsertBefore(first, Instruction.Create(Call, os));
    il.InsertBefore(first, Instruction.Create(Ldc_I4, android));
    il.InsertBefore(first, Instruction.Create(Bne_Un, first));
    foreach (var op in body) il.InsertBefore(first, op);
    il.InsertBefore(first, Instruction.Create(Ret));
}

OnAndroid(triple.Methods.Single(m => m.Name == "CreateCurrentSystem"),
    Instruction.Create(Newobj, system.Methods.Single(m => m.Name == ".ctor")));
OnAndroid(system.Methods.Single(m => m.Name == "get_Target"), Instruction.Create(Ldc_I4, android));

// Bionic has a different errno accessor and sysconf numbering than glibc.
var errno = unix.Methods.Single(m => m.Name == "__errno_location");
var bionic = new MethodDefinition("__errno", errno.Attributes, errno.ReturnType) {
    PInvokeInfo = new PInvokeInfo(errno.PInvokeInfo.Attributes, "__errno", errno.PInvokeInfo.Module),
    ImplAttributes = errno.ImplAttributes
};
unix.Methods.Add(bionic);
OnAndroid(unix.Methods.Single(m => m.Name == "get_Errno"),
    Instruction.Create(Call, bionic), Instruction.Create(Ldind_I4));
var ctor = system.Methods.Single(m => m.Name == ".ctor");
var sysconf = ctor.Body.Instructions.Single(i => i.Operand is MethodReference m && m.Name == "Sysconf");
var env = new TypeReference("System", "Environment", module, module.TypeSystem.Object.Scope);
var pageSize = new MethodReference("get_SystemPageSize", module.TypeSystem.Int32, env);
ctor.Body.GetILProcessor().Replace(sysconf.Previous, Instruction.Create(Call, pageSize));
ctor.Body.GetILProcessor().Replace(sysconf, Instruction.Create(Conv_I8));

// No /tmp, glibc or runtime extraction. The NDK-linked helper is installed
// alongside the engine, and must not be deleted after NativeLibrary.Load.
// As in upstream LinuxSystem, only ARM64 needs the extra mmh_clear_cache export.
var helper = x64 ? module.GetType("MonoMod.Core.Platforms.Systems.PosixExceptionHelper")
                 : system.NestedTypes.Single(t => t.Name == "ClearCacheExHelper");
OnAndroid(system.Methods.Single(m => m.Name == "CreateNativeExceptionHelper"),
    Instruction.Create(Ldarg_0), Instruction.Create(Ldfld, system.Fields.Single(f => f.Name == "arch")),
    Instruction.Create(Ldstr, x64 ? "libsts2_monomod_x86_64.so" : "libsts2_monomod_arm64.so"),
    Instruction.Create(Ldc_I4_0), Instruction.Create(Call, helper.Methods.Single(m => m.Name == "CreateHelper")));
module.Write(args[1], new WriterParameters { DeterministicMvid = true });
