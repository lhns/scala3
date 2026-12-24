package java.nio.file

trait OpenOption
trait CopyOption

enum LinkOption extends java.lang.Enum[LinkOption] with OpenOption with CopyOption:
  case NOFOLLOW_LINKS

enum FileVisitOption extends java.lang.Enum[FileVisitOption]:
  case FOLLOW_LINKS

enum StandardOpenOption extends java.lang.Enum[StandardOpenOption] with OpenOption:
  case READ, WRITE, APPEND, TRUNCATE_EXISTING, CREATE, CREATE_NEW, DELETE_ON_CLOSE, SPARSE, SYNC, DSYNC
