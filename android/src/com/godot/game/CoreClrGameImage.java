package com.godot.game;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** ARM64 CoreCLR enforces the PE32+ machine even for a pure IL image. */
final class CoreClrGameImage {
	private CoreClrGameImage() {}

	// Only touch a private, unpublished copy. No native entry point, Authenticode,
	// strong name, mixed-mode code, managed native header or unknown CLI flags.
	static boolean prepare(File temp, byte[] scratch) throws IOException {
		try (RandomAccessFile file = new RandomAccessFile(temp, "rw")) {
			long size = file.length();
			if (size < 64) return false;
			ByteBuffer b = ByteBuffer.wrap(scratch).order(ByteOrder.LITTLE_ENDIAN);
			file.readFully(scratch, 0, 64);
			if (b.getShort(0) != 0x5a4d) return false;
			long pe = Integer.toUnsignedLong(b.getInt(60));
			if (pe < 64 || pe + 264 > size) return false;
			file.seek(pe);
			file.readFully(scratch, 0, 264);
			if (b.getInt(0) != 0x4550 || b.getShort(4) != (short) 0x8664
					|| b.getShort(20) != 240 || (b.getShort(22) & 0x2000) == 0
					|| b.getShort(24) != 0x20b || b.getInt(40) != 0
					|| b.getInt(132) != 16 || b.getLong(168) != 0 || b.getInt(252) < 72) return false;
			long cli = Integer.toUnsignedLong(b.getInt(248));
			int sections = Short.toUnsignedInt(b.getShort(6));
			if (sections > 96 || pe + 264 + sections * 40 > size) return false;
			for (int i = 0; i < sections; i++) {
				file.readFully(scratch, 0, 40);
				long delta = cli - Integer.toUnsignedLong(b.getInt(12));
				if (delta < 0 || delta + 72 > Integer.toUnsignedLong(b.getInt(16))) continue;
				long offset = Integer.toUnsignedLong(b.getInt(20)) + delta;
				if (offset + 72 > size) return false;
				file.seek(offset);
				file.readFully(scratch, 0, 72);
				if (b.getInt(0) != 72 || b.getInt(16) != 1 || b.getInt(20) != 0
						|| b.getLong(32) != 0 || b.getLong(64) != 0) return false;
				file.seek(pe + 4);
				file.writeShort(Short.reverseBytes((short) 0xaa64));
				return true;
			}
			return false;
		}
	}
}
