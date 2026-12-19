package com.tradevision.model;

import com.tradevision.service.CallSimulator;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The latest measured record of the call engine: its calls replayed over past candles, grouped
 * by market, timeframe, direction and confidence, with the older years and the most recent year
 * kept apart so a result that only held in the past shows. One document, replaced by each run.
 */
@Document(collection = "call_calibration")
@Data @NoArgsConstructor
public class CallCalibration {
    public static final String LATEST = "latest";
    public static final String RUNNING = "RUNNING", DONE = "DONE", FAILED = "FAILED";

    @Id private String id;
    private String status;
    private Instant startedAt;
    private Instant finishedAt;
    /** What the run is doing, or why it stopped. */
    private String message;
    private List<Group> groups = new ArrayList<>();
    private List<ExitComparison> exits = new ArrayList<>();
    /** The data each market and timeframe was measured on. */
    private List<String> notes = new ArrayList<>();

    /**
     * Calls of one kind. {@code recentFrom} (ms) starts the most recent year, held out from the
     * older ones; {@code lately} covers the last 90 days of the data, for spotting a kind of call
     * that has stopped working. Results saved before it was added have no {@code lately}.
     */
    public record Group(String market, String timeframe, String direction, String bucket, long recentFrom,
                        CallSimulator.Stats all, CallSimulator.Stats older, CallSimulator.Stats recent,
                        CallSimulator.Stats lately) {

        /** Losing lately: 30 calls or more in the last 90 days, losing on average after costs. */
        public boolean losingLately() {
            return lately != null && lately.trades() >= MIN_LATELY && lately.avgRAllAtTarget() < 0;
        }
    }

    public static final int MIN_LATELY = 30;

    /** The two ways of selling, compared for one market and timeframe over every call. */
    public record ExitComparison(String market, String timeframe, CallSimulator.Stats older,
                                 CallSimulator.Stats recent, String verdict) {}
}
