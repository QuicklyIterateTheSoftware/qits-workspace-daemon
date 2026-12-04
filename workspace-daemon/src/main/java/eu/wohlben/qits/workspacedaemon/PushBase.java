package eu.wohlben.qits.workspacedaemon;

import java.util.List;

/**
 * Where pushes go when that is not the clone base (qits-3148): the optional {@code
 * qits.workspace-daemon.git-push-url} ({@code QITS_WORKSPACE_DAEMON_GIT_PUSH_URL}), which
 * qits-workspaces injects while the {@code githost-go-writes} toggle is on, so agent reads and
 * writes can sit on different githosts. Remove with qits-3168.
 *
 * <p>A push names origin as before and gets {@code remote.origin.pushurl} on its own command line:
 * an origin under the clone base, with the push base in its place. Never in the repository's
 * config, which {@link GitConfigGuard} keeps free of a {@code pushurl}: agents could write one
 * there. Unset, blank or equal to the clone base, nothing is added and every push is as today.
 */
record PushBase(String cloneBase, String pushBase) {

  static final PushBase NONE = new PushBase("", "");

  static PushBase of(String cloneBase, String pushBase) {
    return new PushBase(normal(cloneBase), normal(pushBase));
  }

  private static String normal(String base) {
    return base == null || base.isBlank() ? "" : Provisioner.trimTrailingSlash(base.trim());
  }

  /** The push url for {@code originUrl}, or null when the push goes to origin's own url. */
  String pushUrl(String originUrl) {
    if (cloneBase.isEmpty()
        || pushBase.isEmpty()
        || pushBase.equals(cloneBase)
        || originUrl == null
        || !originUrl.startsWith(cloneBase + "/")) {
      return null;
    }
    return pushBase + originUrl.substring(cloneBase.length());
  }

  /** The git options a push of {@code originUrl} runs with: none, or its push url. */
  List<String> options(String originUrl) {
    String url = pushUrl(originUrl);
    return url == null ? List.of() : List.of("-c", "remote.origin.pushurl=" + url);
  }
}
