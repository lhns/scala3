package java.io

class FileNotFoundException(msg: String) extends IOException(msg):
  def this() = this(null)
