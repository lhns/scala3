case class Point(x: Int, y: Int):
  def +(o: Point): Point = Point(x + o.x, y + o.y)

enum Color:
  case Red, Green
  case Custom(rgb: Int)

object Config:
  lazy val table: Map[String, Int] = Map("a" -> 1, "b" -> 2)

// top-level lazy val: exercises the VarHandle-based lazy val encoding the Native plugin rewrites
lazy val topLevel: String = "top-" + Config.table.size

object Bigger:
  def main(args: Array[String]): Unit =
    val pts = for x <- List(1, 2, 3); y <- List(10, 20) yield Point(x, y)
    val sum = pts.foldLeft(Point(0, 0))(_ + _)
    val c: Color = Color.Custom(0xff)
    println(s"sum=$sum color=$c ${Color.Red} top=$topLevel n=${pts.size}")
