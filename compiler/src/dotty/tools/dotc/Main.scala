package dotty.tools
package dotc

/** Main class of the `dotc` batch compiler. `--daemon` as the first argument starts scalino's
 *  compile server instead (`ScalinoDaemon`), `--interpret` runs a compiled program through the
 *  tree interpreter (`ScalinoInterpret`) and `--repl` starts the REPL (`ScalinoRepl`). */
object Main extends Driver {
  override def main(args: Array[String]): Unit =
    if args.nonEmpty && args(0) == "--daemon" then ScalinoDaemon.run(args.drop(1))
    else if args.nonEmpty && args(0) == "--interpret" then ScalinoInterpret.run(args.drop(1))
    else if args.nonEmpty && args(0) == "--repl" then ScalinoRepl.run(args.drop(1))
    else super.main(args)
}
