// Must fail to compile: the diagnostics (text, positions, non-ASCII quoting) are compared with the reference's.
object Bad:
  val größe: Int = "Ωmega ✓"
  def f(y: String): Int = y.nonexistent
  val z = undefinedName + 1
  def g(a: Int, b: Int) = a + b
  val w = g(1)
  val v: List[Int] = List("a", 2.5)
