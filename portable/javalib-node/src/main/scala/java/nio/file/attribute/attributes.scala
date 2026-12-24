package java.nio.file.attribute

trait FileAttribute[T]:
  def name(): String
  def value(): T

trait BasicFileAttributes:
  def lastModifiedTime(): FileTime
  def lastAccessTime(): FileTime
  def creationTime(): FileTime
  def isRegularFile(): Boolean
  def isDirectory(): Boolean
  def isSymbolicLink(): Boolean
  def isOther(): Boolean
  def size(): Long
  def fileKey(): Object

final class FileTime private (millis: Long) extends Comparable[FileTime]:
  def toMillis(): Long = millis
  def to(unit: java.util.concurrent.TimeUnit): Long = unit.convert(millis, java.util.concurrent.TimeUnit.MILLISECONDS)
  override def compareTo(o: FileTime): Int = java.lang.Long.compare(millis, o.toMillis())
  override def equals(o: Any): Boolean = o match
    case f: FileTime => f.toMillis() == millis
    case _ => false
  override def hashCode(): Int = java.lang.Long.hashCode(millis)
  override def toString(): String = millis.toString

object FileTime:
  def fromMillis(value: Long): FileTime = new FileTime(value)
