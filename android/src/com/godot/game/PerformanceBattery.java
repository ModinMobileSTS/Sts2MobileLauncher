package com.godot.game;

import android.os.BatteryManager;

import org.json.JSONObject;

import java.util.List;

/** Interpret one recording, never the analyzing phone's battery or a manufacturer allowlist. */
final class PerformanceBattery {
	enum Issue { EXTERNAL, STATUS, CURRENT, VOLTAGE, UNCERTAIN }

	// A broad plausibility window for foreground games, not a device calibration.
	// Both unit interpretations can fit near its edges; those readings cannot vote.
	private static final double MIN_W = 0.05, MAX_W = 60;
	private static final double MIN_V = 1.5, MAX_V = 24;
	private static final double MAX_MA = 1000 * MAX_W / MIN_V;

	private enum Format {
		NEGATIVE_UA(-1000), POSITIVE_UA(1000), NEGATIVE_MA(-1), POSITIVE_MA(1);

		final int rawPerDischargeMa;
		Format(int rawPerDischargeMa) { this.rawPerDischargeMa = rawPerDischargeMa; }
	}

	private final Format format;
	final Issue issue;

	PerformanceBattery(List<JSONObject> systems) {
		int external = 0, discharging = 0, withCurrent = 0, paired = 0;
		int[] votes = new int[Format.values().length];
		Format best = null;
		int most = 0;
		for (JSONObject row : systems) {
			if (integer(row, "plugged") > 0) external++;
			if (!discharging(row)) continue;
			discharging++;
			long raw = rawCurrent(row);
			if (raw == 0) continue;
			withCurrent++;
			double volts = volts(row);
			if (!Double.isFinite(volts)) continue;
			paired++;
			Format candidate = candidate(raw, volts);
			if (candidate != null && ++votes[candidate.ordinal()] > most) {
				best = candidate;
				most = votes[candidate.ordinal()];
			}
		}
		if (external > 0 && external == systems.size()) issue = Issue.EXTERNAL;
		else if (discharging == 0) issue = Issue.STATUS;
		else if (withCurrent == 0) issue = Issue.CURRENT;
		else if (paired == 0) issue = Issue.VOLTAGE;
		// Require a clear majority, and never promote a single tiny µA reading to mA.
		else if (best == null || most * 4 < paired * 3 || (most < 2 && Math.abs(best.rawPerDischargeMa) == 1)) {
			issue = Issue.UNCERTAIN;
		} else issue = null;
		format = issue == null ? best : null;
	}

	boolean positiveDischarge() { return format != null && format.rawPerDischargeMa > 0; }
	boolean milliamps() { return format != null && Math.abs(format.rawPerDischargeMa) == 1; }

	private static Format candidate(long raw, double volts) {
		double wattsIfMa = Math.abs(raw) * volts / 1000;
		boolean ma = wattsIfMa >= MIN_W && wattsIfMa <= MAX_W;
		boolean ua = wattsIfMa >= MIN_W * 1000 && wattsIfMa <= MAX_W * 1000;
		if (ma == ua) return null;
		if (ma) return raw > 0 ? Format.POSITIVE_MA : Format.NEGATIVE_MA;
		return raw > 0 ? Format.POSITIVE_UA : Format.NEGATIVE_UA;
	}

	private static boolean discharging(JSONObject row) {
		return integer(row, "plugged") == 0 && integer(row, "battery_status") == BatteryManager.BATTERY_STATUS_DISCHARGING;
	}

	private static long integer(JSONObject row, String key) {
		Object value = row.opt(key);
		return value instanceof Long n ? n : Long.MIN_VALUE;
	}

	private static long rawCurrent(JSONObject row) {
		long raw = integer(row, "battery_current_ua");
		return raw <= Integer.MIN_VALUE || raw >= Integer.MAX_VALUE ? 0 : raw;
	}

	static double volts(JSONObject row) {
		long raw = integer(row, "battery_mv");
		// Millivolts by contract; some drivers expose the power-supply value in µV.
		if (raw >= MIN_V * 1000 && raw <= MAX_V * 1000) return raw / 1000.0;
		if (raw >= MIN_V * 1e6 && raw <= MAX_V * 1e6) return raw / 1e6;
		return Double.NaN;
	}

	double currentMa(JSONObject row) {
		long raw = rawCurrent(row);
		if (raw == 0) return Double.NaN;
		// Without a convention, keep the standard µA gauge only if the raw value
		// cannot plausibly be mA. Never use this display-only fallback for power.
		if (format == null && Math.abs(raw) <= MAX_MA) return Double.NaN;
		double ma = milliamps() ? raw : raw / 1000.0;
		if (Math.abs(ma) > MAX_MA) return Double.NaN;
		double volts = volts(row);
		if (format != null && discharging(row) && Double.isFinite(volts) && candidate(raw, volts) != format) return Double.NaN;
		return ma;
	}

	double watts(JSONObject row) {
		if (format == null || !discharging(row)) return Double.NaN;
		long raw = rawCurrent(row);
		double volts = volts(row);
		if (candidate(raw, volts) != format) return Double.NaN;
		return raw * volts / (1000.0 * format.rawPerDischargeMa);
	}
}
