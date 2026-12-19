import java.nio.file.Files;
import java.nio.file.Path;
import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassVisitor;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.MethodVisitor;
import static jdk.internal.org.objectweb.asm.Opcodes.*;

// Only for the paired native performance AAR. Keep the original render,
// plugin, swap, error handling and input queue order, including context loss.
public final class PatchGodotSwap {
    private static final String LIB = "org/godotengine/godot/GodotLib";
    private static final String VIEW = "org/godotengine/godot/gl/GLSurfaceView";
    private static final String HOOK = "sts2AfterSwap";

    public static void main(String[] args) throws Exception {
        Path lib = Path.of(args[0]), thread = Path.of(args[1]);
        ClassReader api = new ClassReader(Files.readAllBytes(lib));
        ClassReader loop = new ClassReader(Files.readAllBytes(thread));
        if (!LIB.equals(api.getClassName()) || !(VIEW + "$GLThread").equals(loop.getClassName())) {
            throw new IllegalArgumentException("Unexpected GLES class pair");
        }
        ClassWriter apiOut = new ClassWriter(api, 0);
        api.accept(apiOut, 0);
        apiOut.visitMethod(ACC_PUBLIC | ACC_STATIC | ACC_NATIVE, HOOK, "(I)V", null, null).visitEnd();
        ClassWriter out = new ClassWriter(loop, ClassWriter.COMPUTE_MAXS);
        loop.accept(new ClassVisitor(ASM8, out) {
            int swaps;
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String sign, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sign, exceptions);
                if (!name.equals("guardedRun") || !desc.equals("()V")) return mv;
                return new MethodVisitor(ASM8, mv) {
                    @Override public void visitMethodInsn(int opcode, String owner, String method, String type, boolean itf) {
                        if (opcode != INVOKEVIRTUAL || !(VIEW + "$EglHelper").equals(owner) || !method.equals("swap") || !type.equals("()I")) {
                            super.visitMethodInsn(opcode, owner, method, type, itf);
                            return;
                        }
                        swaps++;
                        mv.visitLdcInsn("sts2.egl");
                        mv.visitMethodInsn(INVOKESTATIC, "android/os/Trace", "beginSection", "(Ljava/lang/String;)V", false);
                        super.visitMethodInsn(opcode, owner, method, type, itf);
                        mv.visitMethodInsn(INVOKESTATIC, "android/os/Trace", "endSection", "()V", false);
                        mv.visitInsn(DUP);
                        mv.visitMethodInsn(INVOKESTATIC, LIB, HOOK, "(I)V", false);
                    }
                };
            }
            @Override public void visitEnd() {
                if (swaps != 1) throw new IllegalStateException("Expected exactly one EGL swap, got " + swaps);
                super.visitEnd();
            }
        }, 0);
        Files.write(lib, apiOut.toByteArray());
        Files.write(thread, out.toByteArray());
    }
}
