package kalandra.deployment

import grit.core.host.MachineName

import utest.*

object KalandraMachinesTests extends TestSuite {

  private val both = Map(
    "KALANDRA_ENGINE_MACHINE" -> "engine-box",
    "KALANDRA_GRIT_MACHINE" -> "coder-box"
  )

  private def read(env: Map[String, String]): Either[String, (String, String)] =
    KalandraMachines.read(env).map(m => (MachineName.value(m.engine), MachineName.value(m.grit)))

  val tests = Tests {
    test(
      "serve's machine is KALANDRA_ENGINE_MACHINE's and grit's is KALANDRA_GRIT_MACHINE's, each trimmed"
    ) {
      read(
        Map("KALANDRA_ENGINE_MACHINE" -> " engine-box ", "KALANDRA_GRIT_MACHINE" -> "coder-box")
      ) ==> Right(("engine-box", "coder-box"))
    }

    test("either variable unset or blank is refused, naming it") {
      (
        read(both - "KALANDRA_ENGINE_MACHINE"),
        read(both + ("KALANDRA_GRIT_MACHINE" -> " "))
      ) ==> (
        Left("KALANDRA_ENGINE_MACHINE is not set: the name of the machine serve runs on"),
        Left(
          "KALANDRA_GRIT_MACHINE is not set: the name of the machine that holds grit and runs its coders"
        )
      )
    }

    test("either variable naming no machine is refused, naming it and why") {
      (
        read(both + ("KALANDRA_ENGINE_MACHINE" -> "Engine-Box")),
        read(both + ("KALANDRA_GRIT_MACHINE" -> "coder_box"))
      ) ==> (
        Left(
          "KALANDRA_ENGINE_MACHINE: a machine's name holds 'E', not a lowercase letter, a digit or '-': Engine-Box"
        ),
        Left(
          "KALANDRA_GRIT_MACHINE: a machine's name holds '_', not a lowercase letter, a digit or '-': coder_box"
        )
      )
    }

    test("both variables naming one machine is refused, naming both") {
      read(both + ("KALANDRA_GRIT_MACHINE" -> "engine-box")) ==> Left(
        "KALANDRA_ENGINE_MACHINE and KALANDRA_GRIT_MACHINE both name engine-box: grit's coders run on a machine other than serve's"
      )
    }
  }
}
