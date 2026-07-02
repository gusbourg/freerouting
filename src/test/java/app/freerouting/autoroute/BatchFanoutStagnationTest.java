package app.freerouting.autoroute;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.autoroute.BatchFanout.FanoutPassResult;
import org.junit.jupiter.api.Test;

class BatchFanoutStagnationTest {

  private static final int LIMIT = 3;

  private static FanoutPassResult result(int routed, int notRouted, int errors, int vias,
      int escaped) {
    return new FanoutPassResult(routed, notRouted, errors, vias, escaped);
  }

  @Test
  void firstPassIsNeverStagnant() {
    assertFalse(BatchFanout.isStagnant(null, result(2, 9, 0, 100, 50), 0, LIMIT));
  }

  @Test
  void identicalPassesBelowLimitAreNotStagnant() {
    FanoutPassResult r = result(2, 9, 0, 100, 50);
    assertFalse(BatchFanout.isStagnant(r, result(2, 9, 0, 100, 50), 0, LIMIT));
    assertFalse(BatchFanout.isStagnant(r, result(2, 9, 0, 100, 50), 1, LIMIT));
  }

  @Test
  void thirdConsecutiveIdenticalPassIsStagnant() {
    FanoutPassResult r = result(2, 9, 0, 100, 50);
    assertTrue(BatchFanout.isStagnant(r, result(2, 9, 0, 100, 50), 2, LIMIT));
  }

  @Test
  void anyProgressResetsStagnation() {
    FanoutPassResult r = result(2, 9, 0, 100, 50);
    // Same routed/failed counts but the board changed (via count) — geometric progress.
    assertFalse(BatchFanout.isStagnant(r, result(2, 9, 0, 101, 50), 2, LIMIT));
    // Escape progress with identical counters.
    assertFalse(BatchFanout.isStagnant(r, result(2, 9, 0, 100, 51), 2, LIMIT));
    // Different routed count.
    assertFalse(BatchFanout.isStagnant(r, result(3, 8, 0, 100, 50), 2, LIMIT));
  }
}
