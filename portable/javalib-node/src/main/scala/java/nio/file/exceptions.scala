package java.nio.file

import java.io.IOException

class FileSystemException(file: String, other: String, reason: String)
    extends IOException(
      (if file == null then "" else file) + (if other == null then "" else " -> " + other) +
        (if reason == null then "" else ": " + reason)):
  def this(file: String) = this(file, null, null)
  def getFile(): String = file
  def getOtherFile(): String = other
  def getReason(): String = reason

class NoSuchFileException(file: String, other: String, reason: String) extends FileSystemException(file, other, reason):
  def this(file: String) = this(file, null, null)

class FileAlreadyExistsException(file: String, other: String, reason: String) extends FileSystemException(file, other, reason):
  def this(file: String) = this(file, null, null)

class DirectoryNotEmptyException(dir: String) extends FileSystemException(dir)

class FileSystemAlreadyExistsException(msg: String) extends RuntimeException(msg):
  def this() = this(null)

class InvalidPathException(input: String, reason: String, index: Int)
    extends IllegalArgumentException(reason + ": " + input):
  def this(input: String, reason: String) = this(input, reason, -1)
  def getInput(): String = input
  def getReason(): String = reason
  def getIndex(): Int = index
