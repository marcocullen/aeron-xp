package org.starquake.observe;

import org.HdrHistogram.Histogram;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.starquake.observe.sbe.MessageHeaderDecoder;
import org.starquake.observe.sbe.MessageHeaderEncoder;
import org.starquake.observe.sbe.ProcessReportDecoder;
import org.starquake.observe.sbe.ProcessReportEncoder;

import java.nio.ByteBuffer;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.DataFormatException;

/**
 * Moves a {@link ProcessReport} to and from its wire format. It runs once a second, off the critical path, so unlike the
 * pricing codecs it may allocate, and it throws on a message that makes no sense.
 *
 * <p>Not thread safe: give each thread its own instance.
 */
final class ProcessReportCodec {
    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final ProcessReportEncoder encoder = new ProcessReportEncoder();
    private final ProcessReportDecoder decoder = new ProcessReportDecoder();
    private final ByteBuffer compressed =
            ByteBuffer.allocate(StageHistograms.create().getNeededByteBufferCapacity());

    /** @return the number of bytes written, header included */
    int encode(ProcessReport report, MutableDirectBuffer buffer) {
        encoder.wrapAndApplyHeader(buffer, 0, headerEncoder)
                .runId(report.runId())
                .lostRecords(report.lostRecords())
                .processKind((short) report.kind().id);

        ProcessReportEncoder.CountersEncoder counters = encoder.countersCount(report.counters().size());
        report.counters().forEach((label, total) -> counters.next().total(total).label(label));

        ProcessReportEncoder.StagesEncoder stages = encoder.stagesCount(report.stages().size());
        report.stages().forEach((stage, histogram) -> {
            compressed.clear();
            int length = histogram.encodeIntoCompressedByteBuffer(compressed);
            stages.next().stageId((short) stage.id).putHistogram(compressed.array(), 0, length);
        });

        encoder.processName(report.process());
        return MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength();
    }

    ProcessReport decode(DirectBuffer buffer, int offset) {
        // Checks the template and throws if it is another. The schema it leaves to us.
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        if (headerDecoder.schemaId() != ProcessReportDecoder.SCHEMA_ID) {
            throw new IllegalArgumentException("not an observation message: schema " + headerDecoder.schemaId());
        }
        long runId = decoder.runId();
        long lostRecords = decoder.lostRecords();
        ProcessKind kind = kind(decoder.processKind());

        Map<String, Long> counters = new LinkedHashMap<>();
        for (ProcessReportDecoder.CountersDecoder counter : decoder.counters()) {
            long total = counter.total();
            counters.put(counter.label(), total);
        }
        Map<Stage, Histogram> stages = new EnumMap<>(Stage.class);
        for (ProcessReportDecoder.StagesDecoder stage : decoder.stages()) {
            Stage id = stage(stage.stageId());
            byte[] bytes = new byte[stage.histogramLength()];
            stage.getHistogram(bytes, 0, bytes.length);
            stages.put(id, histogram(bytes));
        }
        return new ProcessReport(decoder.processName(), kind, runId, lostRecords, counters, stages);
    }

    private static Histogram histogram(byte[] bytes) {
        try {
            return Histogram.decodeFromCompressedByteBuffer(ByteBuffer.wrap(bytes), StageHistograms.HIGHEST_NANOS);
        } catch (DataFormatException e) {
            throw new IllegalArgumentException("unreadable histogram", e);
        }
    }

    private static ProcessKind kind(int id) {
        for (ProcessKind kind : ProcessKind.values()) {
            if (kind.id == id) {
                return kind;
            }
        }
        throw new IllegalArgumentException("unknown process kind: " + id);
    }

    private static Stage stage(int id) {
        for (Stage stage : Stage.values()) {
            if (stage.id == id) {
                return stage;
            }
        }
        throw new IllegalArgumentException("unknown stage: " + id);
    }
}
