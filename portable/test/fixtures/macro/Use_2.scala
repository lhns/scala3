object Use:
  def main(args: Array[String]): Unit =
    val d = Describe.describe("kiwi", "apple", "fig")
    val sq = Squares.squares(10)
    val x = 41
    val s = Simplify.simplify(x + 0)
    val std = Stdlib.run(7, 3, 9, 12, 5, 1)
    val cs = Consts.all
    println(d)
    println(sq)
    println(s)
    println(std)
    println(cs)
