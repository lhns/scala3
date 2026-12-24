package java.util

/** The part of `java.util.EnumSet` that the compiler uses (for Zinc's dependency contexts and use
 *  scopes). Iterates in ordinal order, as the JDK's does.
 */
final class EnumSet[E <: java.lang.Enum[E]] private () extends AbstractSet[E]:
  private val elements = new TreeMap[Integer, E]

  override def add(e: E): Boolean = elements.put(e.ordinal(), e) == null
  override def iterator(): Iterator[E] = elements.values().iterator()
  override def size(): Int = elements.size()

object EnumSet:
  def noneOf[E <: java.lang.Enum[E]](elementType: Class[E]): EnumSet[E] = new EnumSet[E]

  def of[E <: java.lang.Enum[E]](e: E): EnumSet[E] =
    val set = new EnumSet[E]
    set.add(e)
    set

  def of[E <: java.lang.Enum[E]](e1: E, e2: E): EnumSet[E] =
    val set = of(e1)
    set.add(e2)
    set
