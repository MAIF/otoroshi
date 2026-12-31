package otoroshi.storage

/**
 * The pattern given to `keys` and `allMatching`. `*` stands for any characters, everything else for itself, and the whole
 * key has to match: it means the same thing for the datastores that look for the keys themselves as for redis.
 *
 * The parts between the `*` are looked for one after the other in the key, there is no regular expression here.
 */
class KeyPattern(pattern: String) {

  private val parts: Array[String] = pattern.split("\\*", -1)
  private val first: String        = parts.head
  private val last: String         = parts.last

  def matches(key: String): Boolean = {
    if (parts.length == 1) key == pattern
    else if (key.length < first.length + last.length || !key.startsWith(first) || !key.endsWith(last)) false
    else {
      val end  = key.length - last.length
      var from = first.length
      var i    = 1
      while (i < parts.length - 1 && from >= 0) {
        val index = key.indexOf(parts(i), from)
        from = if (index < 0 || index + parts(i).length > end) -1 else index + parts(i).length
        i += 1
      }
      from >= 0
    }
  }
}

object KeyPattern {

  /** the same pattern for the LIKE of a sql database, whose escape character is `\` */
  def toSqlLike(pattern: String): String =
    pattern.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_").replace("*", "%")
}
