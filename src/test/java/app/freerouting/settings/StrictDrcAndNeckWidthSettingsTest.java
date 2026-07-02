package app.freerouting.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import app.freerouting.settings.sources.CliSettings;
import org.junit.jupiter.api.Test;

/** CLI plumbing and helper semantics for the strict_drc and neck_width_um settings. */
class StrictDrcAndNeckWidthSettingsTest {

  @Test
  void cliFlagsReachRouterSettings() {
    CliSettings cli = new CliSettings(new String[]{
        "--router.strict_drc=true", "--router.neck_width_um=250"});
    RouterSettings settings = cli.getSettings();
    assertTrue(settings.isStrictDrc());
    assertEquals(250.0, settings.getNeckWidthUm(), 1e-9);
  }

  @Test
  void defaultsAreOff() {
    RouterSettings settings = new RouterSettings();
    assertFalse(settings.isStrictDrc());
    assertEquals(0.0, settings.getNeckWidthUm(), 1e-9);
  }

  @Test
  void cloneCarriesTheNewFields() {
    RouterSettings settings = new RouterSettings();
    settings.strictDrc = true;
    settings.neckWidthUm = 130.0;
    RouterSettings copy = settings.clone();
    assertTrue(copy.isStrictDrc());
    assertEquals(130.0, copy.getNeckWidthUm(), 1e-9);
  }
}
