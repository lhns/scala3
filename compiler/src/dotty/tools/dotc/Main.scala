package dotty.tools
package dotc

/** Main class of the `dotc` batch compiler. `--daemon` as the first argument starts scalino's
 *  compile server instead (`ScalinoDaemon`). */
object Main extends Driver {
  override def main(args: Array[String]): Unit =
    if args.nonEmpty && args(0) == "--daemon" then ScalinoDaemon.run(args.drop(1))
    else super.main(args)
}
