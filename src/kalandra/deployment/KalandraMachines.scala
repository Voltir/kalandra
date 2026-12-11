package kalandra.deployment

import grit.core.host.MachineName

import kalandra.edge.Mount

/** The two machines kalandra runs on, which every machine's environment must name alike:
  * `engine`, where serve runs ([[Mount.EngineMachineVar]]), and `grit`, another, which holds
  * [[Kalandra.GritRepository]]'s clone and runs its coders' workflows
  * ([[KalandraMachines.GritMachineVar]]).
  */
final case class KalandraMachines private (engine: MachineName, grit: MachineName) {

  /** How many runs each machine other than serve's takes at once: `grit`, two. */
  def runs: Map[MachineName, Int] = Map(grit -> 2)
}

object KalandraMachines {

  /** `KALANDRA_GRIT_MACHINE`: the variable naming the machine that holds grit's clone and runs
    * its coders.
    */
  val GritMachineVar: String = "KALANDRA_GRIT_MACHINE"

  /** The machines `env` names; or why not, by the variable's name: one unset, one not a
    * machine's name ([[MachineName.of]]), or both naming one machine.
    */
  def read(env: Map[String, String]): Either[String, KalandraMachines] = {
    def named(variable: String, what: String): Either[String, MachineName] =
      env.get(variable).map(_.trim).filter(_.nonEmpty) match {
        case None => Left(s"$variable is not set: the name of the machine $what")
        case Some(text) => MachineName.of(text).left.map(why => s"$variable: $why")
      }
    for {
      engine <- named(Mount.EngineMachineVar, "serve runs on")
      grit <- named(GritMachineVar, "that holds grit and runs its coders")
      _ <- Either.cond(
        engine != grit,
        (),
        s"${Mount.EngineMachineVar} and $GritMachineVar both name $engine: " +
          "grit's coders run on a machine other than serve's"
      )
    } yield KalandraMachines(engine, grit)
  }
}
