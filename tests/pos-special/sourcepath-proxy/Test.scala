// `p.C` has no companion and is compiled from the sourcepath: `C()` needs its constructor proxy
object Test:
  def f: p.C = p.C()
