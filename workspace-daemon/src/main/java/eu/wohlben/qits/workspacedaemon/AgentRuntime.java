package eu.wohlben.qits.workspacedaemon;

import eu.wohlben.qits.agents.AgentCommands;
import eu.wohlben.qits.agents.AgentLaunchMode;
import eu.wohlben.qits.agents.AgentLaunchRequest;
import eu.wohlben.qits.agents.AgentLaunchService;
import eu.wohlben.qits.agents.AgentMcpScope;
import eu.wohlben.qits.agents.AgentSurface;
import eu.wohlben.qits.agents.AgentType;
import eu.wohlben.qits.agents.EntityFacts;
import eu.wohlben.qits.commands.AgentSessionRef;
import eu.wohlben.qits.commands.Command;
import eu.wohlben.qits.commands.CommandKind;
import eu.wohlben.qits.commands.CommandRegistry;
import eu.wohlben.qits.commands.CommandStore;
import eu.wohlben.qits.workspacedaemon.protocol.AgentActivity;
import eu.wohlben.qits.workspacedaemon.protocol.DaemonMessage;
import eu.wohlben.qits.workspacedaemon.protocol.DaemonProtocol.AgentState;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.jboss.logging.Logger;

/**
 * The agents this workspace hosts, and their harnesses (qits-1152, D5, D14, D16, D18).
 *
 * <p>A workspace hosts several agents. Each has its own agent worktree ({@link AgentWorktrees}),
 * its own harness process, its own launch service — so its own entity name — and its own
 * credential. Whether only one harness runs at a time is the host's decision (D14); this class
 * starts, stops and resumes whichever agent it is asked to.
 *
 * <p><b>Yield and resume.</b> Yielding stops the harness and keeps everything else. Resuming starts
 * it again with the agent's last session id, when that session's files are still there. They are
 * under the shared harness volume ({@code /claude-home}), keyed by the agent's working directory,
 * and the worktree is on the workspace volume, so both outlive a container restart. A credential
 * volume that did not — swapped for an empty one — is what a start's {@code restorable} answers
 * (qits-2088): the host holds every session the daemon shipped it, and puts the missing one back
 * ({@link SessionFiles}) before the harness resumes it.
 *
 * <p><b>What is remembered where.</b> The credential lives only in memory and only in the harness
 * process's environment (D18). The rest of an agent's description — work item, wrapper branch,
 * harness, session id — is written beside its worktree as {@code agent.json}, so a restarted daemon
 * can still list and clean up an agent the host has not started again. The host's row is the
 * authority; the file is a cache of it.
 *
 * <p><b>Turns into a terminal.</b> An interactive harness takes typed turns only once it is up, so
 * every turn typed into one goes through a {@link TerminalTurnGate}: held until the harness's first
 * {@code SessionStart} hook, then typed in order. That covers the host's turns and a launch's
 * second opening turn alike. The library types each turn on one line ({@code TerminalTurns}).
 */
final class AgentRuntime implements AutoCloseable {

  private static final Logger LOG = Logger.getLogger(AgentRuntime.class);

  /** The file beside an agent's worktree that describes it. Holds no credential. */
  static final String METADATA_FILE = "agent.json";

  /**
   * What the host asks for in {@code POST agent-worktrees}. {@code agentConfig} is null when the
   * start names no {@code qits-agent-config} repository; like {@code env} it is kept in memory only.
   * {@code restorable} is the host saying it holds a copy of {@code sessionId} (qits-2088): a
   * Claude session whose files are missing here is then refused with {@link
   * SessionMissingException} rather than started fresh, so the host can put them back first.
   */
  record Start(
      String agentId,
      String workId,
      String entityId,
      String wrapperBranch,
      AgentType harness,
      String sessionId,
      Map<String, String> env,
      String instruction,
      AgentSurface surface,
      AgentLaunchMode mode,
      EntityFacts entity,
      AgentConfigCheckout.AgentConfig agentConfig,
      boolean restorable,
      boolean standing) {

    /** A non-standing start (every start before qits-4213). */
    Start(
        String agentId,
        String workId,
        String entityId,
        String wrapperBranch,
        AgentType harness,
        String sessionId,
        Map<String, String> env,
        String instruction,
        AgentSurface surface,
        AgentLaunchMode mode,
        EntityFacts entity,
        AgentConfigCheckout.AgentConfig agentConfig,
        boolean restorable) {
      this(
          agentId,
          workId,
          entityId,
          wrapperBranch,
          harness,
          sessionId,
          env,
          instruction,
          surface,
          mode,
          entity,
          agentConfig,
          restorable,
          false);
    }

    /** A start the host offers no session copy for: every start before qits-2088. */
    Start(
        String agentId,
        String workId,
        String entityId,
        String wrapperBranch,
        AgentType harness,
        String sessionId,
        Map<String, String> env,
        String instruction,
        AgentSurface surface,
        AgentLaunchMode mode,
        EntityFacts entity,
        AgentConfigCheckout.AgentConfig agentConfig) {
      this(
          agentId, workId, entityId, wrapperBranch, harness, sessionId, env, instruction, surface,
          mode, entity, agentConfig, false);
    }

    /** A start without an agent config checkout: today's start, field for field. */
    Start(
        String agentId,
        String workId,
        String entityId,
        String wrapperBranch,
        AgentType harness,
        String sessionId,
        Map<String, String> env,
        String instruction,
        AgentSurface surface,
        AgentLaunchMode mode,
        EntityFacts entity) {
      this(
          agentId, workId, entityId, wrapperBranch, harness, sessionId, env, instruction, surface,
          mode, entity, null);
    }
  }

  /** What {@link #start} did. */
  record Started(
      String agentId,
      Path path,
      String commandId,
      boolean launched,
      boolean resumed,
      String sessionId) {}

  /** What {@link #turn} did. */
  record Turn(boolean delivered, String commandId, String kind, boolean restarted) {}

  /** One agent as {@code GET agent-worktrees} reports it. */
  record View(
      String agentId,
      String workId,
      String wrapperBranch,
      Path path,
      boolean harnessRunning,
      String commandId,
      String sessionId,
      List<AgentWorktrees.RepoState> repositories) {}

  /**
   * What a launch service is built from: everything per agent, nothing shared. {@code credential}
   * is the agent's own token, for the platform MCP servers' header — never the workspace's.
   */
  record Seat(
      String agentId,
      String workId,
      String entityId,
      String wrapperBranch,
      Path directory,
      EntityFacts entity,
      AgentCommands commands,
      Optional<String> credential) {}

  /** A session id reaches a path and an argv: it is held to a safe shape. */
  private static final java.util.regex.Pattern SESSION_ID =
      java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

  /** The agent's own token, from its start's {@code env}; empty when it carried none. */
  static Optional<String> credential(Map<String, String> env) {
    String token = env == null ? null : env.get(OriginSync.AGENT_CREDENTIAL);
    return token == null || token.isBlank() ? Optional.empty() : Optional.of(token);
  }

  /**
   * The shared plugin cache on the harness volume, as far as a start needs it: which plugins are
   * there, and installing one. {@link eu.wohlben.qits.agents.AgentPluginService} in production.
   */
  interface PluginCache {
    Set<String> installedIds();

    void install(String pluginId);
  }

  /** The marketplace every key of an agent's {@code enabledPlugins} names. */
  static final String MARKETPLACE_SUFFIX = "@claude-plugins-official";

  /** Builds an agent's launch service; {@link ControlSocket} holds the shared parts. */
  @FunctionalInterface
  interface LaunchFactory {
    AgentLaunchService create(Seat seat);
  }

  /** An agent this process knows, because the host started it since the daemon came up. */
  private static final class Agent {
    final String agentId;
    volatile String workId;
    volatile String entityId;
    volatile String wrapperBranch;
    volatile AgentType harness;
    volatile String sessionId;
    volatile Map<String, String> env = Map.of();
    volatile AgentSurface surface = AgentSurface.TICKET_DISPATCH;
    volatile AgentLaunchMode mode = AgentLaunchMode.CHAT;
    volatile boolean standing;
    volatile String commandId;
    volatile Path directory;
    volatile AgentLaunchService launch;

    /** The agent's {@code qits-agent-config} work tree, handed to a Claude launch; or null. */
    volatile Path configDir;

    /** The session this daemon last asked the host to restore (qits-2088); null when none. */
    volatile String restoreAsked;

    Agent(String agentId) {
      this.agentId = agentId;
    }
  }

  private final AgentWorktrees worktrees;
  private final CommandStore store;
  private final CommandRegistry registry;
  private final AgentCommands commands;
  private final LaunchFactory factory;
  private final String claudeMount;
  private final SessionFiles sessionFiles;
  private final TerminalTurnGate terminalTurns;

  /** The agents' config checkouts (qits-1382); null where nothing wired them. */
  private final AgentConfigCheckout configs;

  private final PluginCache plugins;

  /**
   * Whether a harness command has work in flight by its hooks ({@link HookWebhook#inFlight}): what
   * fills {@link AgentWorktrees.CleanupCheck#busy()}.
   */
  private final Predicate<String> inFlight;

  private final Map<String, Agent> agents = new ConcurrentHashMap<>();

  /**
   * The harness commands this runtime terminated itself, by {@code "remove"} or {@code "yield"},
   * and for which agent — kept apart from {@link #commandAgents} because a removal forgets the
   * agent's commands before the exit may have been seen. Taken once by the exit log ({@link
   * #exitOwner}).
   */
  private final Map<String, AgentKillWatch.Owner> stopped = new ConcurrentHashMap<>();

  /**
   * The same commands as {@link #stopped}, for {@link #stoppedByDaemon} (qits-2809) — kept apart
   * because the exit log takes its entry once at the exit, while the harness's {@code SessionEnd}
   * hook may reach the webhook after that. Pruned of the commands the store has evicted whenever
   * one is added, so it stays within the store's bound.
   */
  private final Set<String> daemonStops = ConcurrentHashMap.newKeySet();

  /** Which agent a command belongs to; filled before the spawn so an early hook finds it. */
  private final Map<String, String> commandAgents = new ConcurrentHashMap<>();

  AgentRuntime(
      AgentWorktrees worktrees,
      CommandStore store,
      CommandRegistry registry,
      AgentCommands commands,
      LaunchFactory factory,
      String claudeMount) {
    this(
        worktrees,
        store,
        registry,
        commands,
        factory,
        claudeMount,
        TerminalTurnGate.DEFAULT_TIMEOUT,
        commandId -> false);
  }

  /**
   * @param readyTimeout how long a turn for an interactive harness waits for its {@code
   *     SessionStart} before it is typed anyway
   * @param inFlight whether a harness command still has work in flight ({@link
   *     HookWebhook#inFlight} in production); a busy harness holds up a removal that is not forced
   */
  AgentRuntime(
      AgentWorktrees worktrees,
      CommandStore store,
      CommandRegistry registry,
      AgentCommands commands,
      LaunchFactory factory,
      String claudeMount,
      java.time.Duration readyTimeout,
      Predicate<String> inFlight) {
    this(
        worktrees, store, registry, commands, factory, claudeMount, readyTimeout, inFlight, null,
        null);
  }

  /**
   * @param configs the agents' {@code qits-agent-config} checkouts; null starts every agent
   *     without one
   * @param plugins the shared plugin cache a checkout's enabled plugins are installed into
   */
  AgentRuntime(
      AgentWorktrees worktrees,
      CommandStore store,
      CommandRegistry registry,
      AgentCommands commands,
      LaunchFactory factory,
      String claudeMount,
      java.time.Duration readyTimeout,
      Predicate<String> inFlight,
      AgentConfigCheckout configs,
      PluginCache plugins) {
    this.configs = configs;
    this.plugins = plugins;
    this.inFlight = inFlight;
    this.worktrees = worktrees;
    this.store = store;
    this.registry = registry;
    this.commands = commands;
    this.factory = factory;
    this.claudeMount = claudeMount;
    this.sessionFiles = new SessionFiles(claudeMount);
    this.terminalTurns = new TerminalTurnGate(commands::sendKeystrokes, readyTimeout);
  }

  /** Stops the gate's timer; the harnesses are the commands layer's to stop. */
  @Override
  public void close() {
    terminalTurns.close();
  }

  /**
   * Make the agent's worktrees if missing and start its harness, unless it is already running.
   * Idempotent: a second call with the same agent changes nothing but the facts it carries, and
   * starts a harness that has stopped.
   */
  synchronized Started start(Start request) {
    if (!request.standing() && (request.workId() == null || request.workId().isBlank())) {
      throw new AgentWorktrees.AgentWorktreeException("workId is required");
    }
    if (request.sessionId() != null
        && !request.sessionId().isBlank()
        && !SESSION_ID.matcher(request.sessionId()).matches()) {
      throw new AgentWorktrees.AgentWorktreeException("Invalid sessionId");
    }
    Path directory;
    if (request.standing()) {
      directory = worktrees.base();
      try {
        Files.createDirectories(worktrees.agentDir(request.agentId()));
      } catch (IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    } else {
      directory = worktrees.ensure(request.agentId(), request.wrapperBranch());
    }
    Agent agent = agents.computeIfAbsent(request.agentId(), Agent::new);
    Optional<JsonObject> stored = readMetadata(request.agentId());
    agent.standing = request.standing();
    agent.workId = request.workId();
    agent.entityId = request.entityId();
    agent.wrapperBranch = request.wrapperBranch();
    agent.directory = directory;
    Optional<String> previousCredential = credential(agent.env);
    agent.env = request.env() == null ? Map.of() : Map.copyOf(request.env());
    if (request.surface() != null) {
      agent.surface = request.surface();
    } else if (request.standing()) {
      agent.surface = AgentSurface.PROJECT_AGENT;
    }
    if (request.mode() != null) {
      agent.mode = request.mode();
    }
    if (request.harness() != null) {
      agent.harness = request.harness();
    } else if (agent.harness == null) {
      agent.harness =
          stored.map(m -> m.getString("harness")).flatMap(AgentType::parse).orElse(null);
    }
    if (request.sessionId() != null && !request.sessionId().isBlank()) {
      agent.sessionId = request.sessionId();
    } else if (agent.sessionId == null) {
      agent.sessionId = stored.map(m -> m.getString("sessionId")).orElse(null);
    }
    // The launch service carries the agent's token in its MCP headers, so a new token needs a new
    // service. A running harness keeps the one it started with until it stops.
    if (agent.launch == null
        || (!credential(agent.env).equals(previousCredential) && running(agent) == null)) {
      agent.launch = factory.create(seat(agent, request.entity()));
    }
    if (request.entity() != null) {
      agent.launch.setEntity(request.entity());
    }
    if (!request.standing()
        && request.agentConfig() != null
        && configs != null
        && (agent.harness == null || agent.harness == AgentType.CLAUDE)) {
      agent.configDir = configDir(agent, request).orElse(null);
    }
    writeMetadata(agent);
    Command running = running(agent);
    if (running != null) {
      return new Started(agent.agentId, directory, running.id(), false, false, agent.sessionId);
    }
    if (request.restorable() && restoreWanted(agent)) {
      agent.restoreAsked = agent.sessionId;
      LOG.infof(
          "agent %s: no files for session %s under %s, asking the host to restore its copy",
          agent.agentId, agent.sessionId, claudeMount);
      throw new SessionMissingException(agent.sessionId);
    }
    return launch(agent, request.instruction());
  }

  /**
   * Whether a start should ask the host for the agent's session (qits-2088): a Claude session —
   * Kimi keeps its sessions in a layout of its own, which nothing restores — whose transcript is
   * not where a resume looks for it.
   */
  private boolean restoreWanted(Agent agent) {
    String session = agent.sessionId;
    return session != null
        && agent.harness != AgentType.KIMI
        && sessionFiles.mainFile(agent.directory, session).isPresent()
        && !sessionFilesExist(agent.harness, agent.directory, session);
  }

  /**
   * One chunk of a session file the host holds ({@code POST
   * agent-worktrees/{agentId}/session-files}, qits-2088), written where a resume looks for it
   * ({@link SessionFiles}). Only the session the agent's start named, and never into a running
   * harness's.
   */
  synchronized SessionFiles.Written restoreSessionFile(
      String agentId, String sessionId, String file, long offset, String data, boolean last) {
    Agent agent = known(agentId);
    if (sessionId == null || !sessionId.equals(agent.sessionId)) {
      throw new AgentWorktrees.AgentWorktreeException(
          409, "Session " + sessionId + " is not the session agent " + agentId + " starts");
    }
    if (running(agent) != null) {
      throw new AgentWorktrees.AgentWorktreeException(
          409, "Agent " + agentId + "'s harness is running; its session is not restored under it");
    }
    try {
      SessionFiles.Written written =
          sessionFiles.write(agent.directory, sessionId, file, offset, data, last);
      if (written.restored()) {
        LOG.infof(
            "agent %s: restored %s of session %s from the host (%d bytes)",
            agentId, file, sessionId, written.size());
      }
      return written;
    } catch (IllegalArgumentException e) {
      throw new AgentWorktrees.AgentWorktreeException(e.getMessage());
    } catch (IOException e) {
      LOG.warnf(
          "agent %s: could not restore %s of session %s: %s",
          agentId, file, sessionId, e.getMessage());
      throw new java.io.UncheckedIOException(e);
    }
  }

  /**
   * The agent's config checkout, made if missing, with every plugin its {@code settings.json}
   * enables installed into the shared cache. A plugin that will not install is a warning: the
   * session runs without it rather than not at all.
   */
  private Optional<Path> configDir(Agent agent, Start request) {
    // The commits' scope: the workId when it is a qualified id, else the entity id, which the host
    // fills with one when its workId is a row id.
    String workRef =
        AgentConfigCheckout.qualified(request.workId()) ? request.workId() : request.entityId();
    Optional<Path> tree =
        configs.ensure(
            agent.agentId, agent.wrapperBranch, request.agentConfig(), agent.env, workRef);
    if (tree.isPresent() && plugins != null) {
      installEnabledPlugins(agent.agentId, tree.get());
    }
    return tree;
  }

  private void installEnabledPlugins(String agentId, Path tree) {
    List<String> wanted = enabledPlugins(tree);
    if (wanted.isEmpty()) {
      return;
    }
    Set<String> installed;
    try {
      installed = plugins.installedIds();
    } catch (RuntimeException e) {
      LOG.warnf("agent %s: could not read the installed plugins: %s", agentId, e.getMessage());
      return;
    }
    for (String key : wanted) {
      if (installed.contains(key)) {
        continue;
      }
      try {
        plugins.install(key.substring(0, key.length() - MARKETPLACE_SUFFIX.length()));
      } catch (RuntimeException e) {
        LOG.warnf("agent %s: could not install plugin %s: %s", agentId, key, e.getMessage());
      }
    }
  }

  /**
   * The {@code true} keys of the tree's {@code enabledPlugins} on the one marketplace there is. The
   * file is the agent's to write, so anything malformed reads as nothing enabled; the id itself is
   * pattern-matched by the install before it reaches an argv.
   */
  static List<String> enabledPlugins(Path tree) {
    Path settings = tree.resolve("settings.json");
    if (!Files.isRegularFile(settings, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return List.of();
    }
    try {
      JsonObject enabled =
          new JsonObject(Files.readString(settings)).getJsonObject("enabledPlugins");
      if (enabled == null) {
        return List.of();
      }
      List<String> out = new ArrayList<>();
      for (Map.Entry<String, Object> entry : enabled) {
        if (Boolean.TRUE.equals(entry.getValue())
            && entry.getKey().endsWith(MARKETPLACE_SUFFIX)
            && entry.getKey().length() > MARKETPLACE_SUFFIX.length()) {
          out.add(entry.getKey());
        }
      }
      return out;
    } catch (IOException | RuntimeException e) {
      return List.of();
    }
  }

  private Seat seat(Agent agent, EntityFacts entity) {
    AgentCommands scoped =
        new AgentScopedCommands(
            commands,
            agent.directory,
            () -> harnessEnvironment(agent, worktrees.wrapperName()),
            () -> agent.sessionId,
            () -> agent.harness == null ? null : agent.harness.name(),
            (commandId, command) -> commandAgents.put(commandId, agent.agentId),
            terminalTurns::type);
    return new Seat(
        agent.agentId,
        agent.workId,
        agent.entityId,
        agent.wrapperBranch,
        agent.directory,
        entity,
        scoped,
        credential(agent.env));
  }

  /** The name the harness learns its agent id from (qits-1153: {@code qits wait}). Not secret. */
  static final String AGENT_ID_VARIABLE = "QITS_AGENT_ID";

  /** The name the harness learns its work item from. Not secret. */
  static final String WORK_ID_VARIABLE = "QITS_WORK_ID";

  /** Standing agent checkout variables for {@code qits worktree} (qits-4213). Not secret. */
  static final String WORKTREE_CHECKOUT_VARIABLE = "QITS_WORKTREE_CHECKOUT";
  static final String WORKTREE_WRAPPER_VARIABLE = "QITS_WORKTREE_WRAPPER";
  static final String LEGACY_AGENTS_WRAPPER_VARIABLE = "QITS_AGENTS_DAEMON_WRAPPER";

  /**
   * The agent's {@code env} plus who it is: {@code QITS_AGENT_ID} and {@code QITS_WORK_ID}, so a
   * CLI run inside the harness can name the agent it speaks for. Standing agents also get {@code
   * QITS_WORKTREE_CHECKOUT}, {@code QITS_WORKTREE_WRAPPER}, and {@code QITS_AGENTS_DAEMON_WRAPPER}.
   */
  private static Map<String, String> harnessEnvironment(Agent agent, String wrapperName) {
    Map<String, String> env = new java.util.HashMap<>(agent.env);
    env.put(AGENT_ID_VARIABLE, agent.agentId);
    if (agent.workId != null && !agent.workId.isBlank()) {
      env.put(WORK_ID_VARIABLE, agent.workId);
    }
    if (agent.standing) {
      env.putIfAbsent(WORKTREE_CHECKOUT_VARIABLE, agent.directory.toString());
      env.putIfAbsent(WORKTREE_WRAPPER_VARIABLE, wrapperName);
      env.putIfAbsent(LEGACY_AGENTS_WRAPPER_VARIABLE, wrapperName);
    }
    return env;
  }

  /**
   * Start the harness: resuming the agent's session when its files are there (D5), fresh otherwise.
   * {@code opening} is the first turn either way.
   */
  private Started launch(Agent agent, String opening) {
    String session = agent.sessionId;
    AgentType harness = agent.harness;
    boolean resume = session != null && sessionFilesExist(harness, agent.directory, session);
    if (session != null && !resume) {
      LOG.infof(
          "agent %s: no files for session %s under %s and %s, starting a new session",
          agent.agentId,
          session,
          claudeMount,
          session.equals(agent.restoreAsked)
              ? "the host's restore did not complete"
              : "no copy from the host");
    } else if (resume && session.equals(agent.restoreAsked)) {
      LOG.infof("agent %s: resuming session %s from the host's copy", agent.agentId, session);
    }
    agent.restoreAsked = null;
    Command command = agent.launch.launch(launchRequest(agent, opening, resume ? session : null));
    agent.commandId = command.id();
    commandAgents.put(command.id(), agent.agentId);
    AgentType.parse(command.agentType()).ifPresent(type -> agent.harness = type);
    AgentSessionRef current = command.currentSession();
    if (current != null && current.sessionId() != null) {
      agent.sessionId = current.sessionId();
    }
    writeMetadata(agent);
    return new Started(agent.agentId, agent.directory, command.id(), true, resume, agent.sessionId);
  }

  /**
   * What a launch asks the library for: today's request, plus the agent's config checkout when it
   * has one (qits-1382). Package-private so a test can read it.
   */
  static AgentLaunchRequest launchRequest(Agent agent, String opening, String resumeSessionId) {
    AgentLaunchRequest request =
        new AgentLaunchRequest(
            AgentMcpScope.REPOSITORY,
            agent.surface,
            agent.mode,
            opening,
            resumeSessionId,
            false,
            false,
            agent.harness);
    Path configDir = agent.configDir;
    return configDir == null ? request : request.withAgentConfigDir(configDir);
  }

  /** The launch request the agent's next launch would make; for a test. */
  AgentLaunchRequest nextLaunchRequest(String agentId) {
    return launchRequest(known(agentId), null, null);
  }

  /** Stop the agent's harness and keep everything else (D16). False when none was running. */
  boolean yield(String agentId) {
    Agent agent = known(agentId);
    Command running = running(agent);
    if (running == null) {
      return false;
    }
    stopping(running.id(), new AgentKillWatch.Owner(agentId, "yield"));
    registry.terminate(running.id());
    return true;
  }

  /** The bare ESC byte an interrupt writes, with no trailing Enter. */
  private static final byte[] ESC = {0x1b};

  /** {@code POST …/interrupt} (qits-1667): what refused it, or that it was sent. */
  enum InterruptOutcome {
    INTERRUPTED,
    NO_HARNESS,
    NOT_TERMINAL,
    NOT_STARTED
  }

  /**
   * Interrupt the agent's running {@code TERMINAL} harness: a bare ESC written straight into its
   * PTY, the keystroke a person at the terminal would send to break out of whatever the TUI is
   * doing.
   *
   * <p>Written through {@link #registry} — the same low-level PTY write {@link
   * TerminalTurnGate}'s {@code Typist} is backed by ({@code commands::sendKeystrokes}, which
   * ultimately reaches {@code registry.input}) — and deliberately <b>not</b> through {@link
   * TerminalTurnGate#type}. That would hold the ESC behind any turn still waiting for {@code
   * SessionStart} instead of sending it at once, and {@code sendKeystrokes} always follows the
   * text with an Enter, which would submit whatever already sits in the TUI's input line rather
   * than merely interrupting it.
   *
   * <p>Refused with {@link InterruptOutcome#NOT_STARTED} until the gate has seen the harness's own
   * {@code SessionStart} (or its fallback timeout): before that there is no prompt an ESC could
   * reach, exactly the race {@link TerminalTurnGate} exists to hold turns across.
   */
  InterruptOutcome interrupt(String agentId) {
    Agent agent = known(agentId);
    Command running = running(agent);
    if (running == null) {
      return InterruptOutcome.NO_HARNESS;
    }
    if (running.kind() != CommandKind.TERMINAL) {
      return InterruptOutcome.NOT_TERMINAL;
    }
    if (!terminalTurns.isStarted(running.id())) {
      return InterruptOutcome.NOT_STARTED;
    }
    return registry.input(running.id(), ESC)
        ? InterruptOutcome.INTERRUPTED
        : InterruptOutcome.NO_HARNESS;
  }

  /**
   * Deliver a user turn. A stopped harness is started again with its session first, with the turn
   * as its opening turn. A turn for a running interactive harness is typed once it has started
   * ({@link TerminalTurnGate}).
   */
  synchronized Turn turn(String agentId, String text) {
    Agent agent = known(agentId);
    Command running = running(agent);
    if (running != null) {
      boolean delivered =
          running.kind() == CommandKind.CHAT
              ? registry.chatSend(running.id(), text)
              : terminalTurns.type(running.id(), text);
      if (delivered) {
        return new Turn(true, running.id(), running.kind().name(), false);
      }
    }
    Started started = launch(agent, text);
    Command command = store.find(started.commandId()).orElse(null);
    return new Turn(
        true, started.commandId(), command == null ? null : command.kind().name(), true);
  }

  /** {@code POST …/entity}: the agent's entity facts, and a rename of its live session. */
  int setEntity(String agentId, EntityFacts facts) {
    return known(agentId).launch.setEntity(facts);
  }

  /** {@code POST …/blocked}: the blocked flag alone. */
  int setBlocked(String agentId, boolean blocked, String blockSource) {
    return known(agentId).launch.setBlocked(blocked, blockSource);
  }

  /** The agent's entity facts as its launch service holds them. */
  EntityFacts entity(String agentId) {
    return known(agentId).launch.entity();
  }

  /**
   * The cleanup check for one agent: git's verdict, and whether its harness is busy. A config
   * checkout with changes or commits the git host lacks is named among the dirty repositories as
   * {@code qits-agent-config}.
   */
  AgentWorktrees.CleanupCheck cleanupCheck(String agentId) {
    requireExists(agentId);
    if (isStanding(agentId)) {
      return new AgentWorktrees.CleanupCheck(List.of(), List.of(), List.of(), busy(agentId));
    }
    AgentWorktrees.CleanupCheck check = worktrees.cleanupCheck(agentId);
    if (configs != null && configs.dirty(agentId)) {
      List<String> dirty = new ArrayList<>(check.dirty());
      dirty.add(AgentConfigCheckout.REPOSITORY);
      check =
          new AgentWorktrees.CleanupCheck(List.copyOf(dirty), check.unpushed(), check.inRelease());
    }
    return check.withBusy(busy(agentId));
  }

  /** The agent's config work tree, when it has one. */
  Optional<Path> configTree(String agentId) {
    return configs == null || !worktrees.exists(agentId)
        ? Optional.empty()
        : configs.tree(agentId);
  }

  /** Commit and push the agent's config checkout, off the caller's thread. */
  void syncConfigLater(String agentId) {
    if (configs != null) {
      configs.syncLater(agentId);
    }
  }

  /**
   * Whether the agent's running harness has work in flight (qits-1233). A background subagent runs
   * inside the one harness process, and its {@code Stop} maps to {@code IDLE}: git sees nothing
   * unfinished, and only the hooks know the harness is still working.
   */
  private boolean busy(String agentId) {
    Agent agent = agents.get(agentId);
    Command running = agent == null ? null : running(agent);
    return running != null && inFlight.test(running.id());
  }

  /**
   * Remove the agent: stop its harness, remove its worktrees and local branches, forget it. Refused
   * while there is work that would be lost, or while its harness is busy — stopping it would cut a
   * tool call or a background task off mid-way — unless {@code force}.
   *
   * @return the cleanup check that refused it, or null when it was removed
   */
  synchronized AgentWorktrees.CleanupCheck remove(String agentId, boolean force) {
    requireExists(agentId);
    boolean standing = isStanding(agentId);
    // Saved first, so a checkout whose memories reach the git host no longer holds the removal up.
    if (!standing && configs != null) {
      configs.sync(agentId);
    }
    if (!force) {
      AgentWorktrees.CleanupCheck check = cleanupCheck(agentId);
      if (!check.clean() || check.busy()) {
        return check;
      }
    }
    Agent agent = agents.get(agentId);
    if (agent != null) {
      Command running = running(agent);
      if (running != null) {
        stopping(running.id(), new AgentKillWatch.Owner(agentId, "remove"));
        registry.terminate(running.id());
      }
    }
    if (standing) {
      worktrees.removeAgentDirOnly(agentId);
    } else {
      worktrees.remove(agentId);
    }
    if (!standing && configs != null) {
      configs.remove(agentId);
    }
    agents.remove(agentId);
    commandAgents.values().removeIf(agentId::equals);
    return null;
  }

  /** Every agent with a worktree (or standing agent record) here, known to this process or not. */
  List<View> list() {
    List<View> out = new ArrayList<>();
    for (String agentId : worktrees.agentIds()) {
      if (!worktrees.exists(agentId) && !standingExists(agentId)) {
        continue;
      }
      out.add(view(agentId));
    }
    return out;
  }

  View view(String agentId) {
    requireExists(agentId);
    Agent agent = agents.get(agentId);
    Optional<JsonObject> stored = readMetadata(agentId);
    Command running = agent == null ? null : running(agent);
    boolean standing = isStanding(agentId);
    return new View(
        agentId,
        agent != null ? agent.workId : stored.map(m -> m.getString("workId")).orElse(null),
        agent != null
            ? agent.wrapperBranch
            : stored.map(m -> m.getString("wrapperBranch")).orElse(null),
        standing ? worktrees.base() : worktrees.wrapperDir(agentId),
        running != null,
        agent == null ? null : agent.commandId,
        agent != null ? agent.sessionId : stored.map(m -> m.getString("sessionId")).orElse(null),
        standing ? List.of() : worktrees.status(agentId));
  }

  /** The id of an active standing agent hosted in this workspace, if any (qits-4213). */
  Optional<String> standingAgentId() {
    for (Agent agent : agents.values()) {
      if (agent.standing) {
        return Optional.of(agent.agentId);
      }
    }
    return Optional.empty();
  }

  /** Whether {@code agentId} is a standing project agent rooted at {@code /workspace/base} (qits-4213). */
  boolean isStanding(String agentId) {
    Agent agent = agents.get(agentId);
    if (agent != null) {
      return agent.standing;
    }
    return standingExists(agentId);
  }

  private boolean standingExists(String agentId) {
    if (!AgentWorktrees.validAgentId(agentId)) {
      return false;
    }
    return readMetadata(agentId).map(m -> Boolean.TRUE.equals(m.getBoolean("standing"))).orElse(false);
  }

  /**
   * Records that this runtime is about to terminate {@code commandId} itself, before the SIGTERM,
   * so the exit log and the harness's own {@code SessionEnd} hook both find it (qits-2809).
   */
  private void stopping(String commandId, AgentKillWatch.Owner owner) {
    daemonStops.removeIf(id -> store.find(id).isEmpty());
    daemonStops.add(commandId);
    stopped.put(commandId, owner);
  }

  /**
   * Whether this runtime itself terminated, or is terminating, {@code commandId} by a yield or a
   * remove — what {@link HookWebhook} asks so such a command's {@code SessionEnd} carries no {@code
   * awaitingInput} opinion (qits-2809). Unlike {@link #exitOwner} it forgets nothing: the hook and
   * the exit race, and either may come first.
   */
  boolean stoppedByDaemon(String commandId) {
    return commandId != null && daemonStops.contains(commandId);
  }

  /**
   * Who an exited command ran for, for {@link AgentKillWatch}'s exit log: the agent, and whether
   * this runtime stopped it itself. Forgets the stop, as the exit is seen once. Null for a command
   * that is no agent's here (the sign-in terminal).
   */
  AgentKillWatch.Owner exitOwner(String commandId) {
    if (commandId == null) {
      return null;
    }
    AgentKillWatch.Owner stop = stopped.remove(commandId);
    if (stop != null) {
      return stop;
    }
    String agentId = agentOf(commandId);
    return agentId == null ? null : new AgentKillWatch.Owner(agentId, null);
  }

  /** The agent a command runs for, or null. */
  String agentOf(String commandId) {
    return commandId == null ? null : commandAgents.get(commandId);
  }

  /** The hook that says a harness has started and takes typed turns. */
  static final String SESSION_START = "SessionStart";

  /** The agent's credential, while this process knows it. */
  Optional<Map<String, String>> environment(String agentId) {
    Agent agent = agents.get(agentId);
    return agent == null ? Optional.empty() : Optional.of(agent.env);
  }

  /**
   * Name the agent on an {@link AgentActivity} frame, and keep the agent's session id current: a
   * Kimi session's id is learned from its first hook, and an in-session {@code /resume} switches
   * it. A {@code SessionStart} also releases the turns held for an interactive harness, and an end
   * forgets them.
   */
  DaemonMessage tag(DaemonMessage message) {
    if (!(message instanceof AgentActivity activity) || activity.agentId() != null) {
      return message;
    }
    String agentId = agentOf(activity.commandId());
    if (agentId == null) {
      return message;
    }
    if (SESSION_START.equals(activity.hookEvent())) {
      terminalTurns.started(activity.commandId());
    } else if (AgentState.ENDED.equals(activity.state())) {
      terminalTurns.forget(activity.commandId());
    }
    Agent agent = agents.get(agentId);
    if (agent != null
        && activity.sessionId() != null
        && !activity.sessionId().equals(agent.sessionId)) {
      agent.sessionId = activity.sessionId();
      writeMetadata(agent);
    }
    return activity.withAgentId(agentId);
  }

  /**
   * Hand a stored activity state to the agent's launch service (rename retries, session end). An
   * {@code IDLE} — a {@code Stop}, or a {@code SessionStart} — also syncs the agent's config
   * checkout, off the hook's thread: a turn that ended may have written a memory.
   */
  void onActivity(String commandId, String state) {
    String agentId = agentOf(commandId);
    Agent agent = agentId == null ? null : agents.get(agentId);
    if (agent != null && agent.launch != null) {
      agent.launch.onActivity(commandId, state);
    }
    if (agent != null && AgentState.IDLE.equals(state)) {
      syncConfigLater(agentId);
    }
  }

  /**
   * Whether the harness keeps files for {@code session} under the agent's working directory. Claude
   * keys them by the escaped working directory; Kimi by a key of its own, so its session directory
   * is looked up by name.
   */
  boolean sessionFilesExist(AgentType harness, Path directory, String session) {
    if (claudeMount == null || claudeMount.isBlank() || !session.matches("[A-Za-z0-9._-]+")) {
      return false;
    }
    if (harness == AgentType.KIMI) {
      Path sessions = Path.of(claudeMount, ".kimi-code", "sessions");
      if (!Files.isDirectory(sessions)) {
        return false;
      }
      try (Stream<Path> walk = Files.walk(sessions, 2)) {
        return walk.anyMatch(
            p -> Files.isDirectory(p) && p.getFileName().toString().equals(session));
      } catch (IOException e) {
        return false;
      }
    }
    return sessionFiles.mainFile(directory, session).map(Files::isRegularFile).orElse(false);
  }

  private Command running(Agent agent) {
    String commandId = agent.commandId;
    if (commandId == null) {
      return null;
    }
    return store.find(commandId).filter(Command::isRunning).orElse(null);
  }

  private Agent known(String agentId) {
    Agent agent = agentId == null ? null : agents.get(agentId);
    if (agent == null || agent.launch == null) {
      throw new UnknownAgentException(agentId);
    }
    return agent;
  }

  private void requireExists(String agentId) {
    if (!worktrees.exists(agentId) && !standingExists(agentId)) {
      throw new UnknownAgentException(agentId);
    }
  }

  private Optional<JsonObject> readMetadata(String agentId) {
    Path file = worktrees.agentDir(agentId).resolve(METADATA_FILE);
    if (!Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      return Optional.empty();
    }
    try {
      return Optional.of(new JsonObject(Files.readString(file)));
    } catch (IOException | RuntimeException e) {
      return Optional.empty();
    }
  }

  /** Everything about the agent but its credential, which never reaches disk (D18). */
  private void writeMetadata(Agent agent) {
    JsonObject json =
        new JsonObject()
            .put("agentId", agent.agentId)
            .put("workId", agent.workId)
            .put("entityId", agent.entityId)
            .put("wrapperBranch", agent.wrapperBranch)
            .put("harness", agent.harness == null ? null : agent.harness.name())
            .put("sessionId", agent.sessionId);
    if (agent.standing) {
      json.put("standing", true);
    }
    // Written beside and moved over, so a symbolic link an agent put in its place is replaced,
    // never
    // followed: the daemon writes this file and no other.
    Path dir = worktrees.agentDir(agent.agentId);
    Path temporary = dir.resolve(METADATA_FILE + ".tmp");
    try {
      Files.deleteIfExists(temporary);
      Files.writeString(
          temporary,
          json.encodePrettily(),
          java.nio.file.StandardOpenOption.CREATE_NEW,
          java.nio.file.StandardOpenOption.WRITE);
      Files.move(
          temporary,
          dir.resolve(METADATA_FILE),
          java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      LOG.warnf(
          "could not write %s for agent %s: %s", METADATA_FILE, agent.agentId, e.getMessage());
    }
  }

  /**
   * A start the host said it could restore, of a session whose files are missing (qits-2088): the
   * host puts them back through {@link #restoreSessionFile} and starts again.
   */
  static final class SessionMissingException extends RuntimeException {
    private final String sessionId;

    SessionMissingException(String sessionId) {
      super("No files for session " + sessionId + " here; restore them and start again");
      this.sessionId = sessionId;
    }

    String sessionId() {
      return sessionId;
    }
  }

  /** The agent is not known here: no worktree, or not started since the daemon came up. */
  static final class UnknownAgentException extends RuntimeException {
    UnknownAgentException(String agentId) {
      super(
          "Agent " + agentId + " is not started in this workspace; POST agent-worktrees starts it");
    }
  }
}
