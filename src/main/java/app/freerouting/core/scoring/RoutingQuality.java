package app.freerouting.core.scoring;

import app.freerouting.settings.RouterScoringSettings;
import java.util.Locale;

/**
 * Lexicographic quality key for routed-board candidates.
 *
 * <p>The normalized score is useful for ranking boards with the same connectivity and DRC
 * status, but it must not allow the router to trade away completed connections or clearance
 * correctness for lower route cost. Candidate selection therefore compares hard routing quality
 * first and uses score/geometry only as tie-breakers.
 */
public record RoutingQuality(
    int incompleteCount,
    int clearanceViolationCount,
    float normalizedScore,
    int viaCount,
    int bendCount,
    float traceLengthMm) implements Comparable<RoutingQuality> {

  public static RoutingQuality of(BoardStatistics stats, RouterScoringSettings scoringSettings) {
    if (stats == null) {
      throw new IllegalArgumentException("Board statistics must not be null.");
    }
    if (scoringSettings == null) {
      throw new IllegalArgumentException("Router scoring settings must not be null.");
    }

    return new RoutingQuality(
        value(stats.connections != null ? stats.connections.incompleteCount : null),
        value(stats.clearanceViolations != null ? stats.clearanceViolations.totalCount : null),
        stats.getNormalizedScore(scoringSettings),
        value(stats.vias != null ? stats.vias.totalCount : null),
        value(stats.bends != null ? stats.bends.totalCount : null),
        traceLength(stats));
  }

  public boolean isBetterThan(RoutingQuality other) {
    return compareTo(other) > 0;
  }

  @Override
  public int compareTo(RoutingQuality other) {
    if (other == null) {
      return 1;
    }

    int incompleteCompare = Integer.compare(other.incompleteCount, this.incompleteCount);
    if (incompleteCompare != 0) {
      return incompleteCompare;
    }

    int violationCompare = Integer.compare(other.clearanceViolationCount, this.clearanceViolationCount);
    if (violationCompare != 0) {
      return violationCompare;
    }

    int scoreCompare = Float.compare(this.normalizedScore, other.normalizedScore);
    if (scoreCompare != 0) {
      return scoreCompare;
    }

    int viaCompare = Integer.compare(other.viaCount, this.viaCount);
    if (viaCompare != 0) {
      return viaCompare;
    }

    int bendCompare = Integer.compare(other.bendCount, this.bendCount);
    if (bendCompare != 0) {
      return bendCompare;
    }

    return Float.compare(other.traceLengthMm, this.traceLengthMm);
  }

  public String toSummaryString() {
    return String.format(Locale.US,
        "unrouted=%d violations=%d score=%.2f vias=%d bends=%d length_mm=%.2f",
        incompleteCount,
        clearanceViolationCount,
        normalizedScore,
        viaCount,
        bendCount,
        traceLengthMm);
  }

  private static int value(Integer value) {
    return value != null ? value : 0;
  }

  private static float traceLength(BoardStatistics stats) {
    if (stats.traces == null) {
      return 0f;
    }
    if (stats.traces.totalLengthMm != null) {
      return stats.traces.totalLengthMm;
    }
    return stats.traces.totalLength != null ? stats.traces.totalLength : 0f;
  }
}
