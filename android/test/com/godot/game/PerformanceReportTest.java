package com.godot.game;

import android.app.Application;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 35)
public class PerformanceReportTest {
	@Rule public final TemporaryFolder files = new TemporaryFolder();

	private static final String HEADER = """
		{"event":"session_start","schema":2,"session_elapsed_ns":20,"elapsed_ns":999999999,"model":"测试手机",\
		"columns":["elapsed_ns","interval_ns","render_ns","thread_cpu_ns","swap_ns"]}
		""";

	private File recording(String text) throws IOException {
		File file = files.newFile();
		FileBrowserSupport.writeTextFile(file, text);
		return file;
	}

	@Test public void rotatedSegmentUsesActualRowsAndPerBatchVisibilityForEveryMetric() throws Exception {
		File file = recording(HEADER + """
			{"event":"frames","first_frame_id":450,"dropped_samples":3,"egl_errors":1,\
			"samples":[[120000000,120000000,110000000,30000000,5000000],[130000000,10000000,6000000,7000000,1000000],[180000000,50000000,35000000,25000000,3000000]],\
			"state_runs":[{"sample_index":0,"end_sample_index":0,"visibility":"startup"},{"sample_index":1,"end_sample_index":2,"visibility":"visible"}],\
			"managed_samples":[[800,1000,0,0],null,[20,2000,0,0]],"dropped_gc_events":2,\
			"gc_events":[{"sample_index":0,"start_ns":1000000,"end_ns":3500000},{"frame_id":452,"start_ns":145000000,"end_ns":149000000}],\
			"slow_attribution":[{"elapsed_ns":120000000,"visibility":"visible","dominant":"swap","phases":[{"phase":"load","count":4,"exclusive_ns":100000000}]},\
			{"elapsed_ns":180000000,"dominant":"measured","phases":[{"phase":"load","count":2,"exclusive_ns":3000000},{"phase":"draw","count":1,"exclusive_ns":20000000}]}]}
			{"event":"system","elapsed_ns":185000000,"VmRSS_kb":14000}
			{"event":"frames","first_frame_id":453,"samples":[[210000000,30000000,10000000,8000000,-1],[310000000,100000000,85000000,40000000,-1]],\
			"state_runs":[{"sample_index":0,"end_sample_index":0,"visibility":"visible"},{"sample_index":1,"end_sample_index":1,"visibility":"boundary"}],\
			"managed_samples":[[15,2100,1,0],[-1,3000,1,0]],"gc_events":[{"sample_index":0,"start_ns":190000000,"end_ns":191500000}],\
			"slow_attribution":[{"elapsed_ns":210000000,"phases":[{"phase":"load","count":5,"exclusive_ns":2000000}]}]}
			{"event":"frames","samples":[],"egl_errors":2,"dropped_samples":1}
			{"event":"session_end","frames":999,"dropped_samples":999,"reason":"rotated"}
			""");
		PerformanceReport report = PerformanceReport.read(file);
		assertTrue(report.ended);
		assertEquals(0, report.skipped);
		assertEquals(120_000_000, report.originNs);
		assertEquals(4, report.dropped);
		assertEquals(3, report.errors);
		assertEquals(2, report.droppedGc);
		assertEquals(14000, report.systems.get(0).getInt("VmRSS_kb"));
		PerformanceReport.Summary all = report.all;
		assertEquals(5, all.frames);
		assertEquals(4, all.slow);
		assertEquals(2, all.over50);
		assertEquals(1, all.over100);
		assertEquals(5000.0 / 310, all.fps, 0.001);
		assertEquals(50, all.p50Ms, 0.001);
		assertEquals(120, all.p95Ms, 0.001);
		assertEquals(120, all.p99Ms, 0.001);
		assertEquals(3, all.swapMs, 0.001);
		assertEquals(835, all.allocatedBytes);
		assertEquals(3, all.gcCount);
		assertEquals(8, all.gcMs, 0.001);
		assertEquals(105, all.phases.get(0).totalMs, 0.001);
		assertEquals(11, all.phases.get(0).count);
		assertEquals(450, all.peaks.get(0).frameId);
		assertEquals("startup", all.peaks.get(0).visibility);
		assertEquals(2, all.points.size());
		assertEquals(2, all.points.get(1).frames);
		assertEquals(100, all.points.get(1).maxMs, 0.001);
		assertEquals(5, all.bucketSmooth + all.bucketMild + all.bucketStutter + all.bucketHeavy + all.bucketFreeze);
		assertEquals(1, all.bucketSmooth);
		assertEquals(1, all.bucketFreeze);
		assertEquals(1, all.domSwap);
		assertEquals(1, all.domMeasured);
		assertEquals(190_000_000L, all.spanNs());
		assertEquals(1000.0 / 120.0, all.low1Fps, 0.01);
		assertEquals(2, all.points.get(1).slowCount);
		assertEquals(65.0, all.points.get(1).avgMs, 0.01);
		PerformanceReport.Summary visible = report.visible;
		assertEquals(3, visible.frames);
		assertEquals(2, visible.slow);
		assertEquals(0, visible.over50);
		assertEquals(3000.0 / 90, visible.fps, 0.001);
		assertEquals(30, visible.p50Ms, 0.001);
		assertEquals(50, visible.maxMs, 0.001);
		assertEquals(17, visible.renderMs, 0.001);
		assertEquals(40.0 / 3, visible.cpuMs, 0.001);
		assertEquals(2, visible.swapMs, 0.001);
		assertEquals(35, visible.allocatedBytes);
		assertEquals(2, visible.gcCount);
		assertEquals(5.5, visible.gcMs, 0.001);
		assertEquals("draw", visible.phases.get(0).name);
		assertEquals(5, visible.phases.get(1).totalMs, 0.001);
		assertEquals(7, visible.phases.get(1).count);
		PerformanceReport.Point first = visible.points.get(0);
		assertEquals(2000.0 / 60, first.fps, 0.001);
		assertEquals(180_000_000, first.elapsedNs);
		assertEquals(2, first.peak.index);
		assertEquals(452, first.peak.frameId);
		assertEquals("measured", first.peak.dominant);
		assertEquals("draw", first.peak.topPhase);
		assertEquals(453, visible.points.get(1).peak.frameId);
		assertEquals("unknown", visible.points.get(1).peak.dominant);
		assertEquals(15, PerformanceReport.readBatch(file, visible.peaks.get(1).point)
			.getJSONArray("managed_samples").getJSONArray(0).getLong(0));
	}

	@Test public void legacyWallFallbackDoesNotBiasIntervalsAndTruncationKeepsUsableRows() throws Exception {
		File file = recording("""
			{"event":"session_start","schema":1,"slow_frame_threshold_ns":20000000}
			{"event":"system","elapsed_ns":1}
			{"event":"frames","samples":[[130000000,-1,100000000,90000000,30000000]],"slow_attribution":[{"elapsed_ns":130000000,"dominant":"swap"}]}
			{"event":"frames","samples":[[150000000,20000000,18000000,13000000,-1],[180000000,30000000,10000000,9000000,-1]]}
			{"event":"frames","samples":[[200000000,20000000\
			""");
		PerformanceReport report = PerformanceReport.read(file);
		assertFalse(report.ended);
		assertEquals(1, report.skipped);
		assertEquals(1, report.originNs);
		assertEquals(0, report.visible.frames);
		assertTrue(Double.isNaN(report.visible.fps));
		PerformanceReport.Summary all = report.all;
		assertEquals(3, all.frames);
		assertEquals(2, all.intervals);
		assertEquals(2, all.slow);
		assertEquals(40, all.fps, 0.001);
		assertEquals(20, all.p50Ms, 0.001);
		assertEquals(30, all.maxMs, 0.001);
		assertEquals(130, all.points.get(0).maxMs, 0.001);
		assertTrue(Double.isNaN(all.points.get(0).fps));
		assertEquals(-1, all.allocatedBytes);
		assertEquals(-1, all.peaks.get(0).frameId);
		assertEquals("unknown", all.peaks.get(0).visibility);
		assertEquals("swap", all.peaks.get(0).dominant);
		assertTrue(all.phases.isEmpty());
	}

	@Test public void missingRowsDoNotShiftStateOrGrantVisibilityToUnmatchedPauses() throws Exception {
		PerformanceReport report = PerformanceReport.read(recording(HEADER + """
			{"event":"frames","first_frame_id":80,"samples":[null,[30000000,16670000,1000000,-1,-1],[50000000,20000000,500000,-1,-1]],\
			"state_runs":[{"sample_index":1,"end_sample_index":1,"visibility":"visible"}],"managed_samples":[[200],[0],null],\
			"gc_events":[{"frame_id":80,"start_ns":10,"end_ns":50},{"frame_id":88,"start_ns":20,"end_ns":60},{"sample_index":1,"start_ns":30,"end_ns":20}]}
			{"event":"frames","samples":[[100000000,50000000,1000000,900000,-1]],"slow_attribution":[{"elapsed_ns":100000000,"visibility":"visible"}]}
			"""));
		assertEquals(1, report.skipped);
		assertEquals(2, report.all.slow);
		assertEquals(2, report.all.gcCount);
		assertEquals(0, report.visible.gcCount);
		assertEquals(0, report.visible.allocatedBytes);
		assertEquals(1, report.visible.frames);
		assertTrue(report.visible.peaks.isEmpty());
		assertTrue(Double.isNaN(report.visible.swapMs));
		assertTrue(Double.isNaN(report.visible.cpuMs));
		assertEquals(81, report.visible.points.get(0).peak.frameId);
	}

	@Test public void rankedPeaksRetainCorrectBatchOffsetsAcrossUtf8ChunksAndCrLf() throws Exception {
		StringBuilder text = new StringBuilder(HEADER);
		text.append("{\"event\":\"frames\",\"samples\":[[1000000,1000000,1,1,1]],\"detail\":\"").append("中文".repeat(13000)).append("\"}\r\n");
		for (int i = 1; i <= 25; i++) {
			text.append("{\"event\":\"frames\",\"first_frame_id\":").append(i + 1).append(",\"samples\":[[")
				.append(i * 100_000_000L).append(',').append((i + 20) * 1_000_000).append(",1,1,1]]}\r\n");
		}
		File file = recording(text.toString().stripTrailing());
		PerformanceReport.Summary all = PerformanceReport.read(file).all;
		assertEquals(25, all.slow);
		assertEquals(20, all.peaks.size());
		assertEquals(45, all.peaks.get(0).durationMs, 0.001);
		assertEquals(26, all.peaks.get(19).durationMs, 0.001);
		JSONObject selected = PerformanceReport.readBatch(file, all.peaks.get(7).point);
		assertEquals(19, selected.getLong("first_frame_id"));
		FileBrowserSupport.writeTextFile(file, HEADER);
		assertThrows(IOException.class, () -> PerformanceReport.readBatch(file, all.peaks.get(7).point));
	}

	@Test public void corruptHeadersFailButDeepOrMalformedRowsDoNotHideLaterBatches() throws Exception {
		for (String header : new String[]{"", "{", "{\"event\":\"frames\",\"schema\":2}", "{\"event\":\"session_start\",\"schema\":3}",
				HEADER.replace("interval_ns", "bad_column")}) {
			File file = recording(header);
			assertThrows(IOException.class, () -> PerformanceReport.read(file));
		}
		PerformanceReport report = PerformanceReport.read(recording(HEADER + "{\"event\":\"frames\",\"samples\":" + "[".repeat(8000) + "\n"
			+ "not json\n{\"event\":\"frames\",\"samples\":[[25000000,-1,25000000,12000000,-1]]}\n"));
		assertEquals(2, report.skipped);
		assertEquals(1, report.all.slow);
		assertTrue(Double.isNaN(report.all.maxMs));
		assertTrue(Double.isNaN(report.all.p95Ms));
	}

	private static String discharge(long second, int currentUa) {
		return "{\"event\":\"system\",\"elapsed_ns\":" + second * 1_000_000_000L
			+ ",\"plugged\":0,\"battery_status\":3,\"battery_mv\":4000,\"battery_current_ua\":" + currentUa + "}\n";
	}

	@Test public void legacyPowerWeightsUnevenIntervalsAndMatchesFrameReturnsByTime() throws Exception {
		PerformanceReport.Power power = PerformanceReport.read(recording("{\"event\":\"session_start\",\"schema\":1}\n"
			+ discharge(10, -500_000) + discharge(13, -1_000_000) + discharge(11, -1_500_000) + """
			{"event":"frames","samples":[[10000000000,-1,1,1,0],[11000000000,1,1,1,0],[10500000000,1,1,1,-1],[13000000000,1,1,1,0],[14000000000,1,1,1,0]]}
			{"event":"session_end"}
			""")).power;
		// 2 → 6 W for 1 s, then 6 → 4 W for 2 s. The last second has no battery data.
		assertEquals(4_000_000_000L, power.spanNs);
		assertEquals(3_000_000_000L, power.coveredNs);
		assertEquals(14.0 / 3, power.meanW, 1e-9);
		assertEquals(14.0 / 3.6, power.energyMwh, 1e-9);
		assertEquals(3, power.frames);
		assertEquals(14_000.0 / 3, power.mjPerFrame, 1e-9);
		assertEquals(3.0 / 14, power.fpsPerW, 1e-9);
	}

	@Test public void dischargeUnitsAndPolarityAreInferredWithoutDeviceMetadata() throws Exception {
		for (int raw : new int[]{-1000000, 1000000, -1000, 1000}) {
			String text = discharge(0, raw) + discharge(1, raw * 2) + discharge(2, raw);
			for (int voltage : new int[]{4000, 4000000}) {
				PerformanceReport report = PerformanceReport.read(recording(HEADER + text.replace("\"battery_mv\":4000", "\"battery_mv\":" + voltage)));
				PerformanceReport.Power power = report.power;
				assertEquals(6, power.meanW, 1e-9);
				assertEquals(12 / 3.6, power.energyMwh, 1e-9);
				assertEquals(8, power.peakW, 1e-9);
				assertEquals(Math.signum(raw) * 2000, power.battery.currentMa(report.systems.get(1)), 1e-9);
				assertEquals(4, PerformanceBattery.volts(report.systems.get(1)), 1e-9);
			}
		}
	}

	@Test public void conflictingUnitsOrSignsNeverGetRescaledIndividuallyOrBridged() throws Exception {
		for (int outlier : new int[]{-1000, 1000000, Integer.MAX_VALUE}) {
			PerformanceReport report = PerformanceReport.read(recording(HEADER + discharge(0, 1000) + discharge(1, 1000)
				+ discharge(2, outlier) + discharge(3, 1000) + discharge(4, 1000)));
			assertEquals(4, report.power.samples);
			assertEquals(2_000_000_000L, report.power.coveredNs);
			assertEquals(8.0 / 3.6, report.power.energyMwh, 1e-9);
			assertTrue(Double.isNaN(report.power.battery.currentMa(report.systems.get(2))));
		}
		for (String readings : new String[]{discharge(0, 900), discharge(0, 1) + discharge(1, 1),
				discharge(0, -900000) + discharge(1, 900000), discharge(0, 900) + discharge(1, 900000)}) {
			PerformanceReport.Power power = PerformanceReport.read(recording(HEADER + readings)).power;
			assertEquals(PerformanceBattery.Issue.UNCERTAIN, power.battery.issue);
			assertEquals(0, power.samples);
			assertTrue(Double.isNaN(power.meanW));
		}
	}

	@Test public void ambiguousDischargeScaleCannotTurnMilliwattsIntoWatts() throws Exception {
		// At 4 V these could mean 50–60 mW or 50–60 W. Repetition cannot resolve the units.
		PerformanceReport report = PerformanceReport.read(recording(HEADER + discharge(0, 12500)
			+ discharge(1, 13500) + discharge(2, 15000)));
		assertEquals(PerformanceBattery.Issue.UNCERTAIN, report.power.battery.issue);
		assertTrue(Double.isNaN(report.power.meanW));
		assertTrue(Double.isNaN(report.power.battery.currentMa(report.systems.get(1))));
	}
	@Test public void chargingSamplesCannotVoteForDischargeUnitsOrDirection() throws Exception {
		String plugged = discharge(0, -1000000) + discharge(1, -1000000) + discharge(2, -1000000);
		plugged = plugged.replace("\"plugged\":0", "\"plugged\":2");
		String charging = discharge(3, -1000000).replace("\"battery_status\":3", "\"battery_status\":2");
		PerformanceReport report = PerformanceReport.read(recording(HEADER + plugged + charging
			+ discharge(4, 750) + discharge(5, 1250)));
		PerformanceReport.Power power = report.power;
		assertTrue(Double.isNaN(power.battery.currentMa(report.systems.get(0))));
		assertEquals(2, power.samples);
		assertEquals(1_000_000_000L, power.coveredNs);
		assertEquals(4, power.meanW, 1e-9);
		assertEquals(PerformanceBattery.Issue.EXTERNAL, PerformanceReport.read(recording(HEADER + plugged)).power.battery.issue);
		assertEquals(PerformanceBattery.Issue.STATUS, PerformanceReport.read(recording(HEADER + charging)).power.battery.issue);
		assertEquals(PerformanceBattery.Issue.CURRENT, PerformanceReport.read(recording(HEADER + discharge(0, 0))).power.battery.issue);
		assertEquals(PerformanceBattery.Issue.VOLTAGE, PerformanceReport.read(recording(HEADER + discharge(0, 750)
			.replace("\"battery_mv\":4000", "\"battery_mv\":-1"))).power.battery.issue);
	}

	@Test public void powerPercentilesIncludeValidReadingsWithoutRequiringFrameSamples() throws Exception {
		StringBuilder text = new StringBuilder(HEADER);
		for (int i = 1; i <= 20; i++) text.append(discharge(i, -250_000 * i));
		PerformanceReport.Power power = PerformanceReport.read(recording(text.toString())).power;
		assertEquals(19_000_000_000L, power.spanNs);
		assertEquals(power.spanNs, power.coveredNs);
		assertEquals(19, power.p95W, 0);
		assertEquals(20, power.peakW, 0);
		assertEquals(10.5, power.meanW, 1e-9);
		assertTrue(Double.isNaN(power.mjPerFrame));
		assertTrue(Double.isNaN(power.fpsPerW));
	}

	@Test public void powerNeverBridgesExternalSupplyInvalidReadingsOrLongGaps() throws Exception {
		PerformanceReport.Power power = PerformanceReport.read(recording(HEADER + discharge(0, -1_000_000)
			+ discharge(1, -1_000_000) + """
			{"event":"system","elapsed_ns":2000000000,"plugged":2,"battery_status":3,"battery_mv":4000,"battery_current_ua":-5000000}
			{"event":"frames","samples":[[500000000,1,1,1,0],[2000000000,1,1,1,0],[6000000000,1,1,1,0],[12000000000,1,1,1,-1]]}
			""" + discharge(3, -500_000) + discharge(4, 400_000) + discharge(5, -1_000_000)
			+ discharge(9, -500_000) + discharge(12, -500_000))).power;
		assertEquals(4_000_000_000L, power.coveredNs);
		assertEquals(2.5, power.meanW, 1e-9);
		assertEquals(4, power.peakW, 0);
		assertEquals(10.0 / 3.6, power.energyMwh, 1e-9);
		assertEquals(2, power.frames);
		assertEquals(5000, power.mjPerFrame, 1e-9);
	}

	@Test public void invalidBatteryFieldsAndDuplicateTimesDoNotCreateZeroWattIntervals() throws Exception {
		PerformanceReport.Power power = PerformanceReport.read(recording(HEADER + """
			{"event":"system","elapsed_ns":1,"battery_status":3,"battery_mv":4000,"battery_current_ua":-1000000}
			{"event":"system","elapsed_ns":2,"plugged":0,"battery_mv":4000,"battery_current_ua":-1000000}
			{"event":"system","elapsed_ns":3,"plugged":0,"battery_status":2,"battery_mv":4000,"battery_current_ua":-1000000}
			{"event":"system","elapsed_ns":4,"plugged":0,"battery_status":3,"battery_mv":-1,"battery_current_ua":-1000000}
			{"event":"system","elapsed_ns":5,"plugged":0,"battery_status":3,"battery_mv":4000}
			{"event":"system","elapsed_ns":6,"plugged":0,"battery_status":3,"battery_mv":4000,"battery_current_ua":"-1000000"}
			""" + discharge(1, Integer.MIN_VALUE) + discharge(2, 0) + discharge(3, -800_000) + discharge(3, -800_000))).power;
		assertEquals(2, power.samples);
		assertEquals(3.2, power.peakW, 1e-9);
		assertEquals(0, power.coveredNs);
		assertTrue(Double.isNaN(power.meanW));
		assertTrue(Double.isNaN(power.energyMwh));
	}

	@Test public void lostFramesSuppressEfficiencyButNotBatteryEnergy() throws Exception {
		PerformanceReport.Power power = PerformanceReport.read(recording(HEADER + discharge(0, -1_000_000)
			+ "{\"event\":\"frames\",\"dropped_samples\":1,\"samples\":[[500000000,1,1,1,0]]}\n" + discharge(1, -1_000_000))).power;
		assertEquals(4.0 / 3.6, power.energyMwh, 1e-9);
		assertTrue(Double.isNaN(power.mjPerFrame));
		assertTrue(Double.isNaN(power.fpsPerW));
	}

	@Test public void cancellationIsNotSwallowedAsARecoverableRecordingError() throws Exception {
		File file = recording(HEADER + "{\"event\":\"frames\",\"samples\":[[9000000,9000000,1000000,1000000,0]]}");
		PerformanceReport.Point point = PerformanceReport.read(file).all.points.get(0);
		Thread.currentThread().interrupt();
		try {
			assertThrows(InterruptedIOException.class, () -> PerformanceReport.read(file));
			assertThrows(InterruptedIOException.class, () -> PerformanceReport.readBatch(file, point));
		} finally {
			Thread.interrupted();
		}
	}
}
