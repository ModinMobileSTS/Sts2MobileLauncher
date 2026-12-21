import java.nio.file.Files;
import java.nio.file.Path;
import jdk.internal.org.objectweb.asm.ClassReader;
import jdk.internal.org.objectweb.asm.ClassVisitor;
import jdk.internal.org.objectweb.asm.ClassWriter;
import jdk.internal.org.objectweb.asm.MethodVisitor;
import static jdk.internal.org.objectweb.asm.Opcodes.*;

// Instrument the staged render threads, not the Android decor window. Only the
// matching custom engine implements the post-swap pacing JNI method.
public final class PatchGodotSwap {
    private static final String LIB = "org/godotengine/godot/GodotLib";
    private static final String VIEW = "org/godotengine/godot/gl/GLSurfaceView";
    private static final String VK = "org/godotengine/godot/vulkan/VkRenderer";
    private static final String RECORDER = "com/godot/game/PerformanceRecorder";
    private static final String HOOK = "sts2AfterSwap";

    public static void main(String[] args) throws Exception {
        boolean custom = Boolean.parseBoolean(args[0]);
        if (custom) {
            Path lib = Path.of(args[1]);
            ClassReader api = new ClassReader(Files.readAllBytes(lib));
            if (!LIB.equals(api.getClassName())) throw new IllegalArgumentException("Unexpected GodotLib");
            ClassWriter apiOut = new ClassWriter(api, 0);
            api.accept(apiOut, 0);
            apiOut.visitMethod(ACC_PUBLIC | ACC_STATIC | ACC_NATIVE, HOOK, "(I)V", null, null).visitEnd();
            Files.write(lib, apiOut.toByteArray());
        }
        instrument(Path.of(args[2]), false, custom);
        instrument(Path.of(args[3]), true, custom);
    }

    private static void instrument(Path file, boolean vulkan, boolean custom) throws Exception {
        ClassReader loop = new ClassReader(Files.readAllBytes(file));
        if (!(vulkan ? VK : VIEW + "$GLThread").equals(loop.getClassName())) {
            throw new IllegalArgumentException("Unexpected Godot render class");
        }
        ClassWriter out = new ClassWriter(loop, ClassWriter.COMPUTE_MAXS);
        loop.accept(new ClassVisitor(ASM8, out) {
            int draws, swaps;
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String sign, String[] exceptions) {
                MethodVisitor mv = super.visitMethod(access, name, desc, sign, exceptions);
                if (!name.equals(vulkan ? "onVkDrawFrame" : "guardedRun") || !desc.equals("()V")) return mv;
                return new MethodVisitor(ASM8, mv) {
                    @Override public void visitMethodInsn(int opcode, String owner, String method, String type, boolean itf) {
                        boolean draw = vulkan
                                ? opcode == INVOKESTATIC && LIB.equals(owner) && method.equals("step") && type.equals("()Z")
                                : opcode == INVOKEINTERFACE && (VIEW + "$Renderer").equals(owner) && method.equals("onDrawFrame")
                                  && type.equals("(Ljavax/microedition/khronos/opengles/GL10;)Z");
                        boolean swap = !vulkan && opcode == INVOKEVIRTUAL && (VIEW + "$EglHelper").equals(owner)
                                && method.equals("swap") && type.equals("()I");
                        if (draw) {
                            draws++;
                            mv.visitMethodInsn(INVOKESTATIC, RECORDER, "beginFrame", "()V", false);
                        } else if (swap) {
                            swaps++;
                            mv.visitMethodInsn(INVOKESTATIC, RECORDER, "beforeSwap", "()V", false);
                            if (custom) {
                                mv.visitLdcInsn("sts2.egl");
                                mv.visitMethodInsn(INVOKESTATIC, "android/os/Trace", "beginSection", "(Ljava/lang/String;)V", false);
                            }
                        }
                        super.visitMethodInsn(opcode, owner, method, type, itf);
                        if (draw && vulkan) {
                            mv.visitMethodInsn(INVOKESTATIC, RECORDER, "afterVulkanStep", "()V", false);
                        } else if (swap) {
                            if (custom) mv.visitMethodInsn(INVOKESTATIC, "android/os/Trace", "endSection", "()V", false);
                            // Leave the original status on the stack for EGL_CONTEXT_LOST and other errors.
                            mv.visitInsn(DUP);
                            mv.visitMethodInsn(INVOKESTATIC, RECORDER, "afterSwap", "(I)V", false);
                            if (custom) {
                                mv.visitInsn(DUP);
                                mv.visitMethodInsn(INVOKESTATIC, LIB, HOOK, "(I)V", false);
                            }
                        }
                    }
                };
            }
            @Override public void visitEnd() {
                if (draws != 1 || swaps != (vulkan ? 0 : 1)) {
                    throw new IllegalStateException(loop.getClassName() + ": draws=" + draws + " swaps=" + swaps);
                }
                super.visitEnd();
            }
        }, 0);
        Files.write(file, out.toByteArray());
    }
}
