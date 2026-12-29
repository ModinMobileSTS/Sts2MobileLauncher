package com.godot.game;

import com.google.protobuf.CodedOutputStream;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.*;

public class ExitTraceTest {
	private interface Encoder {
		void write(CodedOutputStream out) throws IOException;
	}

	private static byte[] encode(Encoder encoder) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		CodedOutputStream proto = CodedOutputStream.newInstance(bytes);
		encoder.write(proto);
		proto.flush();
		return bytes.toByteArray();
	}

	private static byte[] tombstone(Encoder fields) throws IOException {
		return encode(out -> {
			out.writeUInt32(5, 321);
			out.writeByteArray(10, encode(signal -> {
				signal.writeInt32(1, 6);
				signal.writeString(2, "SIGABRT");
				signal.writeInt32(3, -6);
				signal.writeString(4, "SI_TKILL");
				signal.writeUInt64(9, 0xcafebabeL);
			}));
			fields.write(out);
		});
	}

	private static byte[] thread(int id, int frames, String symbol) throws IOException {
		return thread(id, frames, symbol, "secret");
	}

	private static byte[] thread(int id, int frames, String symbol, String name) throws IOException {
		byte[] frame = encode(out -> {
			out.writeUInt64(1, 0x123abcL);
			out.writeUInt64(2, 0xcafebabeL);
			out.writeUInt64(3, 0xdeadbeefL);
			out.writeString(4, symbol);
			out.writeUInt64(5, 72);
			out.writeString(6, "/data/app/secret/base.apk!/lib/arm64-v8a/libgodot_android.so");
			out.writeString(8, "bead1234aa55");
		});
		return encode(entry -> {
			entry.writeByteArray(2, encode(value -> {
				value.writeInt32(1, id);
				value.writeString(2, name);
				value.writeByteArray(3, encode(reg -> reg.writeString(1, "secret")));
				for (int i = 0; i < frames; i++) value.writeByteArray(4, frame);
				value.writeByteArray(5, encode(dump -> dump.writeString(4, "secret")));
			}));
			entry.writeUInt32(1, id);
		});
	}

	private static String decode(byte[] trace) throws IOException {
		return ExitTrace.nativeCrash(new ByteArrayInputStream(trace), 321);
	}

	@Test public void preservesSymbolizableFramesAndDestroyedMutexReasonOnly() throws IOException {
		String report = decode(tombstone(out -> {
			out.writeUInt32(6, 324);
			out.writeString(9, "secret");
			out.writeString(14, "FORTIFY: pthread_mutex_lock called on a destroyed mutex (0xdeadbeef) secret");
			out.writeByteArray(15, encode(cause -> cause.writeString(1, "null pointer dereference at secret")));
			out.writeByteArray(15, encode(cause -> {
				cause.writeString(1, "secret");
				cause.writeByteArray(2, encode(error -> {
					error.writeInt32(1, 1);
					error.writeInt32(2, 1);
				}));
			}));
			out.writeByteArray(16, thread(321, 1, "worker"));
			out.writeByteArray(16, thread(324, 1, "Renderer::draw(int)", "Thread-8"));
			for (int tag : new int[]{17, 18, 19, 21, 1001}) out.writeByteArray(tag, encode(data -> data.writeString(1, "secret")));
		}));
		assertTrue(report.contains("fault_tid=324 signal=6 (SIGABRT) code=-6 (SI_TKILL)"));
		assertTrue(report.contains("FORTIFY: pthread_mutex_lock called on a destroyed mutex"));
		assertTrue(report.contains("cause: null pointer dereference"));
		assertTrue(report.contains("cause: SCUDO USE_AFTER_FREE"));
		assertTrue(report.contains("pc 123abc  libgodot_android.so (Renderer::draw+72) (BuildId: bead1234aa55)"));
		assertTrue(report.contains("thread tid=324 Thread-8\n"));
		assertTrue(report.indexOf("thread tid=324") < report.indexOf("thread tid=321"));
		assertTrue(report.contains("worker+72"));
		for (String unsafe : new String[]{"/", "secret", "deadbeef", "cafebabe", "3735928559", "3405691582"}) assertFalse(report.contains(unsafe));
	}

	@Test public void lateFaultTidAndThreadSurviveOtherStackAndFrameLimits() throws IOException {
		String report = decode(tombstone(out -> {
			for (int i = 0; i < 80; i++) out.writeByteArray(16, thread(1000 + i, 32, "loop"));
			out.writeByteArray(16, thread(324, 180, "abort"));
			out.writeUInt32(6, 324);
		}));
		assertTrue(report.contains("thread tid=324\n  #0 pc 123abc  libgodot_android.so (abort+72)"));
		assertTrue(report.indexOf("abort+72") < report.indexOf("loop+72"));
		assertTrue(report.contains("[threads truncated]"));
		assertTrue(report.contains("[frames truncated]"));
		assertTrue(report.length() < 160 * 1024);
	}

	@Test public void redactsFreeTextAndSkipsLargePrivateFieldsWithoutLosingLaterFrames() throws IOException {
		String report = decode(tombstone(out -> {
			out.writeUInt32(6, 324);
			out.writeString(14, "login failed for secret@example.com\nAuthorization: Bearer secret");
			out.writeByteArray(18, new byte[65536]);
			out.writeByteArray(16, thread(324, 1, "token=secret"));
		}));
		assertTrue(report.contains("abort: [redacted]"));
		assertTrue(report.contains("libgodot_android.so"));
		assertFalse(report.contains("secret"));
		assertFalse(report.contains("login"));
	}

	@Test public void rejectsMismatchedPidTruncatedNestedMessagesAndHugeLengths() throws IOException {
		byte[] trace = tombstone(out -> {
			out.writeUInt32(6, 324);
			out.writeByteArray(16, thread(324, 1, "abort"));
		});
		assertThrows(IOException.class, () -> ExitTrace.nativeCrash(new ByteArrayInputStream(trace), 500));
		assertThrows(IOException.class, () -> decode(Arrays.copyOf(trace, trace.length - 1)));
		assertThrows(IOException.class, () -> decode(tombstone(out -> {
			out.writeUInt32(6, 324);
			out.writeTag(14, 2);
			out.writeUInt32NoTag(Integer.MAX_VALUE);
		})));
		assertThrows(IOException.class, () -> decode(tombstone(out -> out.writeString(6, "invalid tid"))));
	}

	private static String anr(String trace) throws IOException {
		return ExitTrace.anr(new ByteArrayInputStream(trace.getBytes(StandardCharsets.UTF_8)));
	}

	@Test public void artKeepsMainFirstAndFiltersMessagesPathsAndOtherProcesses() throws IOException {
		String report = anr("----- pid 321 at 2026-12-29 -----\nCmd line: secret\n"
			+ "\"secret\" daemon prio=5 tid=42 Waiting\n  | sysTid=324 nice=0\n"
			+ "  at java.lang.Object.wait(Native method)\n"
			+ "\"main\" prio=5 tid=1 Native\n  | sysTid=321 nice=0\n"
			+ "  native: #00 pc 000012ab  /data/secret/libc.so (__epoll_pwait+8) (BuildId: aa112233)\n"
			+ "  at android.os.Looper.loop(Looper.java:234)\n"
			+ "  at secret.leak(/data/private.java:9)\n  - locked <0xdeadbeef> (a secret)\n"
			+ "  at secret.leak(Valid.java:1) " + "x".repeat(8192) + "\n"
			+ "----- end 321 -----\n----- pid 456 at 2026-12-29 -----\n"
			+ "\"main\" prio=5 tid=1 Native\n  at secret.other(Other.java:1)\n");
		assertTrue(report.startsWith("thread tid=1 sysTid=321 main\n"));
		assertTrue(report.contains("pc 000012ab  libc.so (__epoll_pwait+8) (BuildId: aa112233)"));
		assertTrue(report.contains("at android.os.Looper.loop:234"));
		assertTrue(report.contains("thread tid=42 sysTid=324\n  at java.lang.Object.wait"));
		assertFalse(report.contains("secret"));
		assertFalse(report.contains("/"));
		assertFalse(report.contains("deadbeef"));
	}

	@Test public void interpreterFramesDoNotHideJavaOrConsumeAnotherThreadsNativeBudget() throws IOException {
		String nativeLine = "  native: #01 pc 00229bd8 /system/lib64/libart.so (ExecuteSwitchImplAsm+8)\n";
		String javaLine = "  at com.example.Reader.read(Reader.kt:19)\n";
		String report = anr("\"main\" prio=5 tid=1 Runnable\n" + nativeLine.repeat(180)
			+ "  at secret.fail(/data/private.java:9)\n"
			+ "  at org.godotengine.godot.GodotLib.setup(Native method)\n" + javaLine.repeat(160)
			+ "\"RenderThread\" sysTid=45\n" + javaLine.repeat(140)
			+ "  #00 pc 00001abc /system/lib64/libhwui.so\n");
		String main = report.substring(0, report.indexOf("thread sysTid=45"));
		assertTrue(main.contains("#127 pc 00229bd8"));
		assertFalse(main.contains("#128 pc"));
		assertTrue(main.contains("at org.godotengine.godot.GodotLib.setup\n"));
		assertEquals(127, main.lines().filter(line -> line.contains("Reader.read:19")).count());
		assertTrue(main.contains("[frames truncated]"));
		assertFalse(report.contains("secret"));
		assertTrue(report.contains("#0 pc 00001abc  libhwui.so"));
	}

	@Test public void anrCapsFramesAndSkipsMalformedInput() throws IOException {
		assertThrows(IOException.class, () -> anr("secret\n  at private.message(SourceFile:89)"));
		String report = anr("\"main\" prio=5 tid=1 Runnable\n" + "  at example.Do.work(SourceFile:22)\n".repeat(500)
			+ "\"RenderThread\" sysTid=45\n  native: #00 pc 00001abc /system/lib64/libhwui.so");
		assertTrue(report.contains("[frames truncated]"));
		assertTrue(report.contains("thread sysTid=45 RenderThread\n  #0 pc 00001abc  libhwui.so"));
		assertTrue(report.length() < 8192);
	}
}
