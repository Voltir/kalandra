package kalandra.main

import java.nio.file.Path

import scala.concurrent.duration.Duration

import grit.assembly.estimate.CharEstimate
import grit.chat.look.Theme
import grit.chat.run.Chat
import grit.core.classify.ClearedClassifier
import grit.core.clock.{Clock, Fresh}
import grit.core.host.Admissions
import grit.core.id.ConversationId
import grit.core.model.ModelId
import grit.core.place.Directory
import grit.core.store.Origin
import grit.core.visibility.Clearances
import grit.host.checkout.{LocalInstructions, Redaction}
import grit.host.machine.{LocalAdmissions, LocalMachine}
import grit.kit.deployment.{Deployment, RepositoryClone}
import grit.kit.environment.Secrets
import grit.kit.run.{Kit, KitFailure, LocalEdge, LocalTools}

import org.slf4j.LoggerFactory
import kalandra.deployment.{Kalandra, KalandraMachines}
import kalandra.edge.Mount

/** `kalandra serve`: serves the kalandra deployment until the process is
  * stopped; `kalandra machine`, the workflows of this machine beside it; `kalandra
  * chat`, the chat on this terminal in its room; `kalandra cache-report
  * [conversation-id]`, what a conversation's model calls read from and wrote to the cache
  * (the chat's, with no id); `kalandra run-report [conversation-id]`, how its turns spent
  * their rounds; `kalandra work [--dry] <file>`, a proposal, [[Proposer]]; `kalandra amendments
  * <directory>`, [[Amendments]]; `kalandra export`, [[Export]], through a running serve. It reads the environment alone: `GRIT_DATABASE_URL` (default
  * [[Main.DefaultDatabase]]; kalandra opens `grit_kalandra`, or a database whose name starts
  * `grit_kalandra_`, and refuses any other, [[Main.environment]]) and `KALANDRA_CHECKOUT`, the grit checkout its
  * room is (default `$HOME/Projects/grit`); [[grit]]'s clone; and `KALANDRA_LISTEN`, where serve's
  * edge listens and where the commands that go through a running serve reach it
  * ([[Mount.listening]]); and `KALANDRA_ENGINE_MACHINE` and `KALANDRA_GRIT_MACHINE`, the machines
  * it runs on, which every machine's environment names alike ([[KalandraMachines.read]]).
  * `serve`, `machine` and `chat` run turns: each needs
  * `ANTHROPIC_API_KEY` and `JEV_API_KEY`, and is refused without either; its coders call
  * OpenRouter with `OPENROUTER_API_KEY`.
  */
object Main {

  /** `grit`: the project grit's own work is planned in. */
  val Planned: String = "grit"

  /** Which grit this jar was built against, as its build wrote it (`0.3.0-SNAPSHOT at <commit>`
    * for a snapshot); `unknown` in a build that wrote none.
    */
  lazy val GritBuilt: String =
    Option(getClass.getResourceAsStream("/kalandra/grit.txt"))
      .map(in => scala.util.Using.resource(in)(i => new String(i.readAllBytes(), "UTF-8")).trim)
      .getOrElse("unknown")

  /** kalandra's database's name, and, followed by `_`, how each other it opens begins. */
  private val Own: String = "grit_kalandra"

  /** No machine guard, for the chat's and the proposer's tools: they offer reading alone, and run
    * no command for one to judge.
    */
  def unguarded: ClearedClassifier =
    ClearedClassifier.none("kalandra's chat and proposer offer reading alone, and run no command")

  /** `jdbc:postgresql://localhost:5432/grit_kalandra`. */
  val DefaultDatabase: String = s"jdbc:postgresql://localhost:5432/$Own"

  /** What a refusal over a missing or malformed key ends with: where the key goes. */
  val KeysHint: String = "kalandra reads its keys from .env in its checkout"

  /** `env`, or why its turns cannot run: `ANTHROPIC_API_KEY` unset or blank. Without it the kit
    * answers turns with the stub model, which a command meant to run turns must not.
    */
  def keyed(env: Map[String, String]): Either[String, Map[String, String]] =
    Either.cond(
      env.get("ANTHROPIC_API_KEY").exists(_.trim.nonEmpty),
      env,
      s"ANTHROPIC_API_KEY is not set, and kalandra's turns call Claude through it; $KeysHint"
    )

  /** `failure` for a person: its message, and [[KeysHint]] when a key was missing. */
  def said(failure: KitFailure): String = failure match {
    case KitFailure.Unconfigured(_) => s"${failure.message}; $KeysHint"
    case _ => failure.message
  }

  /** `env` as the kit is given it, or why not: `GRIT_DATABASE_URL` names a database other than
    * `grit_kalandra` or one whose name starts `grit_kalandra_`, judged by the name before any
    * `?` of parameters.
    */
  def environment(
      env: Map[String, String]
  ): Either[String, Map[String, String]] = {
    val url = env.getOrElse("GRIT_DATABASE_URL", DefaultDatabase)
    val path = url.takeWhile(_ != '?')
    val database = path.substring(path.lastIndexOf('/') + 1)
    Either.cond(
      database == Own || database.startsWith(s"${Own}_"),
      env + ("GRIT_DATABASE_URL" -> url),
      s"GRIT_DATABASE_URL names $database; kalandra opens $Own, or a database whose name starts ${Own}_"
    )
  }

  /** The checkout, as `env` names it (`KALANDRA_CHECKOUT`, else `Projects/grit` in
    * `HOME`), or why it is no directory.
    */
  def checkout(env: Map[String, String]): Either[String, Directory] =
    Directory.of(
      env.getOrElse(
        "KALANDRA_CHECKOUT",
        s"${env.getOrElse("HOME", "")}/Projects/grit"
      )
    )

  /** kalandra's own checkout, the clone its coders work in, as `env` names it
    * (`KALANDRA_REPOSITORY`, which `bin/kalandra` sets to the checkout it runs from; else
    * `Projects/kalandra` in `HOME`), or why it is no directory.
    */
  def own(env: Map[String, String]): Either[String, Directory] =
    Directory.of(
      env.getOrElse(
        "KALANDRA_REPOSITORY",
        s"${env.getOrElse("HOME", "")}/Projects/kalandra"
      )
    )

  /** grit's clone on the machine that holds it ([[KalandraMachines.GritMachineVar]]), as `env`
    * there names it: `KALANDRA_GRIT_CLONE` (else `Projects/grit` in `HOME`), its working copies
    * under `KALANDRA_GRIT_COPIES` (else `.local/share/grit/copies/grit` in `HOME`). Read on every
    * machine, it is opened only on that one.
    */
  def grit(env: Map[String, String]): RepositoryClone = {
    val home = env.getOrElse("HOME", "")
    Kalandra.clone(
      Kalandra.GritRepository,
      Path.of(env.getOrElse("KALANDRA_GRIT_CLONE", s"$home/Projects/grit")),
      Path.of(env.getOrElse("KALANDRA_GRIT_COPIES", s"$home/.local/share/grit/copies/grit"))
    )
  }

  def main(args: Array[String]): Unit = {
    val ran: Either[String, Unit] = args.toList match {
      case List("serve") => serve(sys.env)
      case List("machine") => machine(sys.env)
      case List("chat") =>
        // DBOS's threads are non-daemon: the process ends here, once the chat has closed.
        chat(sys.env).map(_ => sys.exit(0))
      case "work" :: rest =>
        // DBOS's threads are non-daemon: the process ends here, once the run has ended.
        Proposer.run(sys.env, rest.toVector, java.nio.file.Path.of("")).map(_ => sys.exit(0))
      case "cache-report" :: id if id.sizeIs <= 1 =>
        report(sys.env, "cache-report", id.headOption, Kit.cacheReport)
      case "run-report" :: id if id.sizeIs <= 1 =>
        report(sys.env, "run-report", id.headOption, Kit.runReport)
      case List("amendments", into) =>
        Amendments.run(sys.env, java.nio.file.Path.of(into)).map(n => println(s"$n amendments"))
      case List("export", project, into) =>
        Export.run(sys.env, project, java.nio.file.Path.of(into)).map(n => println(s"$n files"))
      case _ =>
        Left(
          "usage: kalandra serve | kalandra machine | kalandra chat | " +
            "kalandra cache-report [conversation-id] | kalandra run-report [conversation-id] | " +
            "kalandra work [--dry] <file> | kalandra amendments <directory> | " +
            "kalandra export <project> <directory>"
        )
    }
    ran.left.foreach { why =>
      System.err.println(s"[kalandra] $why")
      sys.exit(1)
    }
  }

  private def serve(raw: Map[String, String]): Either[String, Unit] =
    for {
      env <- environment(raw).flatMap(keyed)
      (_, kalandra) <- deployed(env)
      _ = System.err.println(s"[kalandra] grit $GritBuilt")
      _ <- Kit.serve(kalandra, env).left.map(said)
    } yield ()

  /** The workflows of this machine (`GRIT_MACHINE`, else its host's name) beside the serve that
    * is the engine, until the process is stopped ([[Kit.serveMachine]]): refused when kalandra
    * hosts nothing there or it is serve's own, or as the kit refuses.
    */
  private def machine(raw: Map[String, String]): Either[String, Unit] =
    for {
      env <- environment(raw).flatMap(keyed)
      (_, kalandra) <- deployed(env)
      _ = System.err.println(s"[kalandra] grit $GritBuilt")
      _ <- Kit.serveMachine(kalandra, env).left.map(said)
    } yield ()

  /** The checkout `env` names, and kalandra over it, as every command that runs its turns or
    * reads them builds it; or why not.
    */
  private def deployed(env: Map[String, String]): Either[String, (Directory, Deployment)] =
    for {
      dir <- checkout(env)
      at <- Mount.listening(env)
      machines <- KalandraMachines.read(env)
      callers <- Mount.callers(Kalandra.Owner, machines.engine, env)
      own <- own(env)
      kalandra <- Kalandra.deployment(dir, own, grit(env), machines, at, callers)
    } yield (dir, kalandra)

  /** The chat on this terminal, in the checkout's room, until the person quits: on the engine
    * serve holds, attached, or on one it starts here when none runs. Its log goes to
    * `chat.log` under [[logs]], never to the screen.
    */
  private def chat(raw: Map[String, String]): Either[String, Unit] = {
    // Before anything loads slf4j (DBOS does): a log line on stderr would paint over the screen.
    val log = logs(raw).resolve("chat.log")
    val _ = System.setProperty("org.slf4j.simpleLogger.logFile", log.toString)
    val read = for {
      env <- environment(raw).flatMap(keyed)
      (dir, kalandra) <- deployed(env)
      secrets <- Secrets
        .of(env, kalandra, LocalMachine.hostName())
        .left
        .map(r => said(KitFailure.Unconfigured(r)))
    } yield (dir, kalandra, secrets)
    // The capabilities are opened in matches, not a for: a for's closures would capture them.
    read.flatMap { (dir, kalandra, secrets) =>
      val clock = Clock.system()
      val fresh = Fresh.random()
      // The coding tools' commands wait for this machine's memory and CPU, as grit.app's do.
      secrets.admissions match {
        case None =>
          Left(
            said(
              KitFailure.Capacities(
                s"no directory keeps it: set ${Secrets.AdmissionsVar}, XDG_STATE_HOME or HOME"
              )
            )
          )
        case Some(at) =>
          LocalAdmissions.open(at, secrets.database.endpoint.toString) match {
            case Left(why) => Left(said(KitFailure.Capacities(why)))
            case Right(admissions) =>
              try chatting(raw, log, dir, kalandra, secrets, clock, fresh, admissions)
              finally admissions.close()
          }
      }
    }
  }

  /** [[chat]] once this machine's admissions are open: its coding tools over them. */
  private def chatting(
      raw: Map[String, String],
      log: java.nio.file.Path,
      dir: Directory,
      kalandra: Deployment,
      secrets: Secrets,
      clock: Clock^,
      fresh: Fresh^,
      admissions: Admissions^
  ): Either[String, Unit] = {
    // grit.app's redaction: every secret the process holds, OpenRouter's key among them, since
    // a command the tools run sees the process's own environment.
    val tools = new LocalTools(
      kalandra.offer.tools,
      Redaction.of(raw),
      clock,
      fresh,
      None,
      unguarded,
      Clearances.Empty,
      None,
      None,
      admissions
    )
    try
      LocalEdge.over(
        dir,
        tools,
        new LocalInstructions(),
        LoggerFactory.getLogger("kalandra.chat")
      ) match {
        case Left(refused) => Left(refused.refusing("the coding tools"))
        case Right(here) =>
          Kit.console(kalandra, secrets, Duration.Zero, clock, here) match {
            case Left(failure) => Left(said(failure))
            case Right(opener) =>
              Right(
                Chat.run(
                  opener,
                  ChatOrigin(dir),
                  model = ModelId.value(kalandra.policy.turn.first.assignment.ref.model),
                  session = s"kalandra · ${Directory.value(dir)}",
                  Theme.Default,
                  Kalandra.TurnBudget,
                  CharEstimate,
                  prefs = None,
                  log = Some(log),
                  clock,
                  fresh
                )
              )
          }
      }
    finally tools.close()
  }

  /** The report `lines` reads of the conversation `id`, or, with none, of the one `kalandra
    * chat` holds in the checkout, printed a line at a time. Its log goes to `<name>.log` under
    * [[logs]]. No engine is started, and no conversation created.
    */
  private def report(
      raw: Map[String, String],
      name: String,
      id: Option[String],
      lines: (Deployment, Secrets, ConversationId, Clock^) => Either[KitFailure, Vector[String]]
  ): Either[String, Unit] = {
    val _ = System.setProperty(
      "org.slf4j.simpleLogger.logFile",
      logs(raw).resolve(s"$name.log").toString
    )
    val read = for {
      env <- environment(raw)
      (dir, kalandra) <- deployed(env)
      secrets <- Secrets
        .of(env, kalandra, LocalMachine.hostName())
        .left
        .map(r => said(KitFailure.Unconfigured(r)))
    } yield (dir, kalandra, secrets)
    read.flatMap { (dir, kalandra, secrets) =>
      val clock = Clock.system()
      val conversation = id match {
        case Some(named) => Right(Some(ConversationId(named)))
        case None => Kit.find(kalandra, secrets, ChatOrigin(dir), clock).left.map(said)
      }
      conversation.flatMap {
        case None => Left(s"no chat has been held in ${Directory.value(dir)} yet")
        case Some(c) =>
          lines(kalandra, secrets, c, clock).left.map(said).map(_.foreach(println))
      }
    }
  }

  /** The conversation `kalandra chat` holds in the checkout `checkout`. */
  def ChatOrigin(checkout: Directory): Origin = Origin.Tui(checkout, "chat")

  /** Where `env`'s logs go: `KALANDRA_LOGS`, or `logs` under the working directory. */
  def logs(env: Map[String, String]): Path = Path.of(env.getOrElse("KALANDRA_LOGS", "logs"))
}
