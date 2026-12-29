package com.godot.game;

import com.google.protobuf.CodedInputStream;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Projects Android debuggerd/proto/tombstone.proto and ART traces onto shareable stack data. */
final class ExitTrace {
	private static final int INPUT_LIMIT = 8 * 1024 * 1024;
	private static final int OTHER_LIMIT = 96 * 1024;
	private static final int FRAME_LIMIT = 128;
	// Android truncates native thread names at 15 bytes. Keep known runtime names, not arbitrary labels.
	private static final Pattern THREAD_NAME = Pattern.compile("main|megacrit\\.sts2re|Thread-[0-9]{1,8}|GLThread(?: [0-9]{1,8})?"
		+ "|RenderThread|AudioTrack|Finalizer|SGen worker|\\.NET (?:Finalizer|TP Worker|TP Gate|Timer|Debugger|DebugPipe|ThreadPool)"
		+ "|FMOD (?:Studio(?: upd| sam| ban)?|Mixer|Stream|mixer thre|stream thr|file threa|nonblockin)");
	private static final Pattern MODULE = Pattern.compile("[A-Za-z0-9_+.-]{1,96}\\.(?:so|oat|odex|dex)|base\\.apk|linker(?:64)?|app_process64|\\[vdso]");
	private static final Pattern SYMBOL = Pattern.compile("[A-Za-z_$~][A-Za-z0-9_$.~]*(?:::[A-Za-z_$~][A-Za-z0-9_$.~]*)*");
	private static final Pattern BUILD_ID = Pattern.compile("[a-fA-F0-9]{2,128}");
	private static final Pattern SIGNAL_NAME = Pattern.compile("SIG(?:ABRT|BUS|FPE|ILL|SEGV|SYS|TRAP|STKFLT|KILL|QUIT|XCPU|XFSZ)");
	private static final Pattern CODE_NAME = Pattern.compile("SI_(?:USER|KERNEL|QUEUE|TIMER|TKILL|ASYNCIO|MESGQ)|SEGV_(?:MAPERR|ACCERR|BNDERR|PKUERR|MTEAERR|MTESERR)|BUS_(?:ADRALN|ADRERR|OBJERR)|FPE_(?:INTDIV|INTOVF|FLTDIV|FLTOVF|FLTUND|FLTRES|FLTINV|FLTSUB)|ILL_(?:ILLOPC|ILLOPN|ILLADR|ILLTRP|PRVOPC|PRVREG|COPROC|BADSTK)|SYS_SECCOMP|TRAP_(?:BRKPT|TRACE|HWBKPT)");
	private static final Pattern FORTIFY = Pattern.compile("FORTIFY: (?:pthread_(?:mutex|rwlock|cond)_(?:lock|unlock|trylock|timedlock|destroy|rdlock|wrlock|wait|signal|broadcast) called on a destroyed (?:mutex|rwlock|condition variable)|(?:memcpy|memmove|memset|strcpy|strcat|strlen|read|write|recvfrom|sendto|fread|fwrite|FD_SET|FD_CLR|FD_ISSET)\\b)");
	private static final String[] CATEGORIES = {
		"FORTIFY", "Scudo ERROR: corrupted chunk header", "Scudo ERROR: invalid chunk state",
		"Scudo ERROR: out of memory", "Scudo ERROR", "GWP-ASan", "stack corruption detected",
		"stack overflow", "null pointer dereference", "attempt to read from execute-only memory",
		"JNI DETECTED ERROR IN APPLICATION", "terminating with uncaught exception", "fdsan"
	};
	private static final String[] MEMORY_ERRORS = {"UNKNOWN", "USE_AFTER_FREE", "DOUBLE_FREE", "INVALID_FREE", "BUFFER_OVERFLOW", "BUFFER_UNDERFLOW"};

	private static String category(String text) {
		Matcher fortify = FORTIFY.matcher(text);
		if (fortify.lookingAt()) return fortify.group();
		for (String known : CATEGORIES) {
			if (text.regionMatches(true, 0, known, 0, known.length())) return known;
		}
		return "";
	}

	private static final class Stack {
		String tid = "", sysTid = "", name = "";
		final StringBuilder frames = new StringBuilder();
		// ART can print a long native interpreter stack before the first Java frame.
		int nativeCount, javaCount;
		boolean truncated;

		void nativeFrame(String pc, String file, String symbol, String offset, String buildId) {
			String module = file.substring(file.lastIndexOf('/') + 1);
			frames.append("  #").append(nativeCount++).append(" pc ").append(pc).append("  ")
				.append(MODULE.matcher(module).matches() ? module : "<unknown>");
			// Drop arguments, which can include source paths or string literals in demangled names.
			int args = symbol.indexOf('(');
			if (args >= 0) symbol = symbol.substring(0, args);
			if (symbol.length() <= 192 && SYMBOL.matcher(symbol).matches()) {
				frames.append(" (").append(symbol);
				if (!offset.isEmpty()) frames.append('+').append(offset);
				frames.append(')');
			}
			if (BUILD_ID.matcher(buildId).matches()) frames.append(" (BuildId: ").append(buildId).append(')');
			frames.append('\n');
		}
	}

	private static final class Stacks {
		final StringBuilder primary = new StringBuilder(), others = new StringBuilder();
		boolean omitted;

		void add(Stack stack, boolean priority) {
			if (stack == null || stack.frames.length() == 0) return;
			StringBuilder out = priority && primary.length() == 0 ? primary : others;
			if (out.length() + stack.frames.length() > OTHER_LIMIT) {
				omitted = true;
				return;
			}
			out.append("thread");
			if (!stack.tid.isEmpty()) out.append(" tid=").append(stack.tid);
			if (!stack.sysTid.isEmpty()) out.append(" sysTid=").append(stack.sysTid);
			if (THREAD_NAME.matcher(stack.name).matches()) out.append(' ').append(stack.name);
			out.append('\n').append(stack.frames);
			if (stack.truncated) out.append("  [frames truncated]\n");
		}

		String finish(StringBuilder header) {
			header.append(primary).append(others);
			if (omitted) header.append("[threads truncated]\n");
			return header.toString();
		}
	}

	private final CodedInputStream proto;
	private int tag, fields;

	private ExitTrace(InputStream input) {
		// FileInputStream.skip can seek past EOF, hiding a truncated final field.
		proto = CodedInputStream.newInstance(new FilterInputStream(input) {
			private byte[] discard;

			@Override public long skip(long n) throws IOException {
				if (discard == null) discard = new byte[4096];
				int read = in.read(discard, 0, (int) Math.min(n, discard.length));
				if (read <= 0) throw new IOException("Truncated tombstone");
				return read;
			}
		});
		proto.setSizeLimit(INPUT_LIMIT + 1);
	}

	private int field() throws IOException {
		tag = proto.readTag();
		if (++fields > 300_000 || proto.getTotalBytesRead() > INPUT_LIMIT) throw new IOException("Tombstone too large");
		if (tag == 0 && proto.getBytesUntilLimit() > 0) throw new IOException("Truncated tombstone");
		return tag >>> 3;
	}

	private long number() throws IOException {
		if ((tag & 7) != 0) throw new IOException("Invalid tombstone number");
		return proto.readUInt64();
	}

	private int length() throws IOException {
		if ((tag & 7) != 2) throw new IOException("Invalid tombstone field");
		long size = proto.readUInt64();
		if (size < 0 || size > INPUT_LIMIT - proto.getTotalBytesRead()) throw new IOException("Invalid tombstone length");
		return (int) size;
	}

	private void skip() throws IOException {
		switch (tag & 7) {
			case 2 -> proto.skipRawBytes(length());
			case 0, 1, 5 -> proto.skipField(tag);
			default -> throw new IOException("Invalid tombstone wire type");
		}
	}

	private String text(int max) throws IOException {
		int size = length();
		if (size > max) {
			proto.skipRawBytes(size);
			return "";
		}
		return new String(proto.readRawBytes(size), StandardCharsets.UTF_8);
	}

	static String nativeCrash(InputStream input, int expectedPid) throws IOException {
		return new ExitTrace(input).tombstone(expectedPid);
	}

	private String tombstone(int expectedPid) throws IOException {
		boolean matched = false, hasAbort = false;
		String tid = "";
		String signal = "", abort = "";
		StringBuilder causes = new StringBuilder();
		Stacks stacks = new Stacks();
		// Map order is arbitrary and even the top-level fault tid may follow the threads.
		ArrayList<Stack> pending = new ArrayList<>();
		int pendingSize = 0;
		for (int f; (f = field()) != 0;) {
			switch (f) {
				case 5 -> {
					if (expectedPid <= 0 || number() != expectedPid) throw new IOException("Tombstone PID mismatch");
					matched = true;
				}
				case 6 -> {
					long value = number();
					if (value <= 0 || value > Integer.MAX_VALUE || !tid.isEmpty()) throw new IOException("Invalid tombstone tid");
					tid = Long.toString(value);
					for (Stack stack : pending) stacks.add(stack, stack.tid.equals(tid));
					pending.clear();
				}
				case 10 -> signal = signal();
				case 14 -> {
					hasAbort = true;
					abort = category(text(4096));
				}
				case 15 -> {
					String cause = cause();
					if (!cause.isEmpty() && causes.length() < 512) causes.append("cause: ").append(cause).append('\n');
				}
				case 16 -> {
					Stack stack = threadEntry();
					if (!tid.isEmpty()) stacks.add(stack, stack.tid.equals(tid));
					else {
						pendingSize += stack.frames.length();
						if (pending.size() >= 2048 || pendingSize > 4 * 1024 * 1024) throw new IOException("Too many pending stacks");
						pending.add(stack);
					}
				}
				default -> skip();
			}
		}
		if (!matched || tid.isEmpty() || signal.isEmpty()) throw new IOException("Incomplete tombstone");
		StringBuilder out = new StringBuilder("pid=").append(expectedPid).append(" fault_tid=").append(tid).append(' ').append(signal).append('\n');
		if (hasAbort) out.append("abort: ").append(abort.isEmpty() ? "[redacted]" : abort).append('\n');
		return stacks.finish(out.append(causes));
	}

	private String signal() throws IOException {
		int limit = proto.pushLimit(length());
		int number = 0, code = 0;
		String name = "", codeName = "";
		for (int f; (f = field()) != 0;) {
			switch (f) {
				case 1 -> number = (int) number();
				case 2 -> name = text(16);
				case 3 -> code = (int) number();
				case 4 -> codeName = text(32);
				default -> skip();
			}
		}
		proto.popLimit(limit);
		if (number <= 0) throw new IOException("Invalid tombstone signal");
		return "signal=" + number + (SIGNAL_NAME.matcher(name).matches() ? " (" + name + ")" : "")
			+ " code=" + code + (CODE_NAME.matcher(codeName).matches() ? " (" + codeName + ")" : "");
	}

	private String cause() throws IOException {
		int limit = proto.pushLimit(length());
		String reason = "", memory = "";
		for (int f; (f = field()) != 0;) {
			if (f == 1) reason = category(text(1024));
			else if (f == 2) {
				int inner = proto.pushLimit(length());
				int tool = 0, type = 0;
				for (int k; (k = field()) != 0;) {
					if (k == 1) tool = (int) number();
					else if (k == 2) type = (int) number();
					else skip();
				}
				proto.popLimit(inner);
				memory = (tool == 0 ? "GWP_ASAN" : tool == 1 ? "SCUDO" : "memory error") + " "
					+ MEMORY_ERRORS[type > 0 && type < MEMORY_ERRORS.length ? type : 0];
			} else skip();
		}
		proto.popLimit(limit);
		return memory.isEmpty() ? reason : memory;
	}

	private Stack threadEntry() throws IOException {
		int limit = proto.pushLimit(length());
		Stack stack = new Stack();
		long key = 0, id = 0;
		for (int f; (f = field()) != 0;) {
			if (f == 1) key = number();
			else if (f == 2) {
				int inner = proto.pushLimit(length());
				for (int k; (k = field()) != 0;) {
					switch (k) {
						case 1 -> id = number();
						case 2 -> stack.name = text(64);
						case 4 -> {
							if (stack.nativeCount < FRAME_LIMIT) frame(stack);
							else { stack.truncated = true; skip(); }
						}
						default -> skip();
					}
				}
				proto.popLimit(inner);
			} else skip();
		}
		proto.popLimit(limit);
		if (key <= 0 || key > Integer.MAX_VALUE || (id != 0 && key != id)) throw new IOException("Invalid thread entry");
		stack.tid = Long.toString(key);
		return stack;
	}

	private void frame(Stack stack) throws IOException {
		int limit = proto.pushLimit(length());
		long pc = 0, offset = 0;
		String symbol = "", file = "", buildId = "";
		for (int f; (f = field()) != 0;) {
			switch (f) {
				case 1 -> pc = number();
				case 4 -> symbol = text(1024);
				case 5 -> offset = number();
				case 6 -> file = text(1024);
				case 8 -> buildId = text(128);
				default -> skip();
			}
		}
		proto.popLimit(limit);
		stack.nativeFrame(Long.toHexString(pc), file, symbol, Long.toUnsignedString(offset), buildId);
	}

	private static final Pattern THREAD = Pattern.compile("\"([^\"]*)\" (?:daemon )?(?:prio=[0-9]+ )?(tid|sysTid)=([0-9]{1,9})\\b");
	private static final Pattern SYSTEM_TID = Pattern.compile("\\| sysTid=([0-9]{1,9})\\b");
	private static final Pattern JAVA_FRAME = Pattern.compile("at ([A-Za-z_$][A-Za-z0-9_$.<>-]{1,255})\\((?:Native [mM]ethod|Unknown [sS]ource|(?:[A-Za-z0-9_$.-]+\\.(?:java|kt)|SourceFile)(?::([0-9]{1,8}))?)\\)");
	private static final Pattern NATIVE_FRAME = Pattern.compile("(?:native: +)?#[0-9]{1,4} +pc +([0-9a-fA-F]{1,16}) +([^ ]+)" +
		"(?: +\\(([^+]*?)\\+([0-9]{1,20})\\))?(?: +\\(BuildId: ([0-9a-fA-F]{2,128})\\))?");

	static String anr(InputStream input) throws IOException {
		BufferedInputStream in = new BufferedInputStream(input);
		Stacks stacks = new Stacks();
		Stack current = null;
		boolean process = false;
		// readLine() would allocate an arbitrarily large string on binary or corrupt input.
		byte[] line = new byte[2048];
		int size = 0, consumed = 0, lines = 0;
		while (consumed++ < INPUT_LIMIT && lines < 100_000) {
			int b = in.read();
			if (b >= 0 && b != '\n') {
				if (size < line.length) line[size] = (byte) b;
				size++;
				continue;
			}
			lines++;
			if (size == 0 && b != -1) continue;
			String text = size > line.length ? "" : new String(line, 0, size, StandardCharsets.UTF_8).trim();
			size = 0;
			if (text.startsWith("----- end ")) break;
			if (text.startsWith("----- pid ")) {
				if (process || current != null) break;
				process = true;
			} else if (text.startsWith("\"")) {
				if (current != null) stacks.add(current, current.name.equals("main"));
				current = null;
				Matcher header = THREAD.matcher(text);
				if (header.lookingAt()) {
					current = new Stack();
					current.name = header.group(1);
					if (header.group(2).equals("tid")) current.tid = header.group(3);
					else current.sysTid = header.group(3);
				}
			} else if (current != null && !text.isEmpty()) anrLine(current, text);
			if (b == -1) break;
		}
		if (current != null) stacks.add(current, current.name.equals("main"));
		if (consumed > INPUT_LIMIT || lines >= 100_000) stacks.omitted = true;
		if (stacks.primary.length() == 0 && stacks.others.length() == 0) throw new IOException("No ANR stacks");
		return stacks.finish(new StringBuilder());
	}

	private static void anrLine(Stack stack, String text) {
		if (text.startsWith("|")) {
			Matcher tid = SYSTEM_TID.matcher(text);
			if (tid.lookingAt()) stack.sysTid = tid.group(1);
		} else if (text.startsWith("at ")) {
			if (stack.javaCount >= FRAME_LIMIT) { stack.truncated = true; return; }
			Matcher frame = JAVA_FRAME.matcher(text);
			if (!frame.matches()) return;
			stack.frames.append("  at ").append(frame.group(1));
			if (frame.group(2) != null) stack.frames.append(':').append(frame.group(2));
			stack.frames.append('\n');
			stack.javaCount++;
		} else if (text.startsWith("native:") || text.startsWith("#")) {
			if (stack.nativeCount >= FRAME_LIMIT) { stack.truncated = true; return; }
			Matcher frame = NATIVE_FRAME.matcher(text);
			if (frame.matches()) stack.nativeFrame(frame.group(1), frame.group(2),
				frame.group(3) == null ? "" : frame.group(3), frame.group(4) == null ? "" : frame.group(4),
				frame.group(5) == null ? "" : frame.group(5));
		}
	}
}
