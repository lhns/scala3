package java.util.stream

import java.util.function.{Consumer, IntFunction}

trait BaseStream[T, S <: BaseStream[T, S]] extends AutoCloseable:
  def iterator(): java.util.Iterator[T]
  def close(): Unit

/** Eager, array-backed stream: just enough for `Files.list/walk/lines` consumers. */
trait Stream[T] extends BaseStream[T, Stream[T]]:
  def toArray[A <: AnyRef](generator: IntFunction[Array[A]]): Array[A]
  def forEach(action: Consumer[_ >: T]): Unit

private[java] object NodeStreams:
  def of[T](items: Seq[T]): Stream[T] = new Stream[T]:
    def iterator(): java.util.Iterator[T] =
      val it = items.iterator
      new java.util.Iterator[T]:
        def hasNext(): Boolean = it.hasNext
        def next(): T = it.next()
    def toArray[A <: AnyRef](generator: IntFunction[Array[A]]): Array[A] =
      val a = generator.apply(items.size)
      var i = 0
      items.foreach { x => a(i) = x.asInstanceOf[A]; i += 1 }
      a
    def forEach(action: Consumer[_ >: T]): Unit = items.foreach(action.accept(_))
    def close(): Unit = ()
