import scala.quoted.*

object Mem:
  opaque type U16 = Int
  object U16:
    def apply(i: Int): U16 = i

type Addr = Mem.U16
type PC = Addr

object Macros:
  inline def pcs: List[PC] = ${ pcsImpl }
  private def pcsImpl(using Quotes): Expr[List[PC]] = '{ List(Mem.U16(1)) }
