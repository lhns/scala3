// failed with "Macro expansion has type List[Int], which does not conform to the expected type List[PC]"
object Test:
  val pcs: List[PC] = Macros.pcs
