package eu.wohlben.qits.workspacedaemon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

/** qits-3148: the push url a push gets, and when it gets none. */
class PushBaseTest {

  private static final String CLONE = "https://githost.qits.example.test/git";
  private static final String PUSH = "https://githost-go.qits.example.test/git";

  @Test
  void anOriginUnderTheCloneBaseIsPushedToThePushBase() {
    PushBase base = PushBase.of(CLONE + "/", PUSH + "/");

    assertEquals(PUSH + "/p1/repo", base.pushUrl(CLONE + "/p1/repo"));
    assertEquals(
        List.of("-c", "remote.origin.pushurl=" + PUSH + "/p1/repo"),
        base.options(CLONE + "/p1/repo"));
  }

  @Test
  void withoutAPushBaseEveryPushIsAsBefore() {
    assertEquals(List.of(), PushBase.NONE.options(CLONE + "/p1/repo"));
    assertEquals(List.of(), PushBase.of(CLONE, null).options(CLONE + "/p1/repo"));
    assertEquals(List.of(), PushBase.of(CLONE, "  ").options(CLONE + "/p1/repo"));
    assertEquals(List.of(), PushBase.of(CLONE, CLONE + "/").options(CLONE + "/p1/repo"));
  }

  @Test
  void anOriginOutsideTheCloneBaseKeepsItsOwnUrl() {
    PushBase base = PushBase.of(CLONE, PUSH);

    assertNull(base.pushUrl("https://elsewhere.example.test/git/p1/repo"));
    assertNull(base.pushUrl(CLONE + "-other/p1/repo"));
    assertNull(base.pushUrl(null));
    assertNull(PushBase.of("", PUSH).pushUrl(CLONE + "/p1/repo"));
  }
}
