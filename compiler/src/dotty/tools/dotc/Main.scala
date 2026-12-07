package dotty.tools
package dotc

/** Main class of the `dotc` batch compiler. `--daemon` as the first argument starts scalino's
 *  compile server instead (`ScalinoDaemon`), `--interpret` runs a compiled program through the
 *  tree interpreter (`ScalinoInterpret`) and `--repl` starts the REPL (`ScalinoRepl`).
 *
 *  Everything runs on a thread with a 512MB stack, as the macro thread (`Splicer`): the main
 *  thread's is the OS default (8MB on macOS and Linux), which the inliner's recursive tree walks
 *  overflow on a 254-field case class (magnolia's tests) where a JVM run with `-Xss` does not. */
object Main extends Driver {
  override def main(args: Array[String]): Unit =
    var failure: Throwable | Null = null
    val body: Runnable = () =>
      try main0(args)
      catch case e: Throwable => failure = e
    val thread = new Thread(null, body, "scalino-dotc", 512L * 1024 * 1024)
    thread.start()
    thread.join()
    if failure != null then throw failure.nn

  private def main0(args: Array[String]): Unit =
    if args.nonEmpty && args(0) == "--daemon" then ScalinoDaemon.run(args.drop(1))
    else if args.nonEmpty && args(0) == "--interpret" then ScalinoInterpret.run(args.drop(1))
    else if args.nonEmpty && args(0) == "--repl" then ScalinoRepl.run(args.drop(1))
    else super.main(args)
}
