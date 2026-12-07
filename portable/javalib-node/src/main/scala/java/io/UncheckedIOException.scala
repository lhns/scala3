package java.io

class UncheckedIOException(message: String, cause: IOException) extends RuntimeException(message, cause):
  def this(cause: IOException) = this(if cause == null then null else cause.toString, cause)
  override def getCause(): IOException = super.getCause().asInstanceOf[IOException]
