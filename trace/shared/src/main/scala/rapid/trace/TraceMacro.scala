package rapid.trace

import scala.quoted.*

/** Writes a call site's trace as a String constant: the definition it is in (as sourcecode's `Enclosing` names it),
  * its file's name and its line. */
private[rapid] object TraceMacro {
  def here(using Quotes): Expr[Trace] = {
    import quotes.reflect.*
    val pos = Position.ofMacroExpansion
    val site = s"${enclosing()}${Trace.Separator}${Trace.fileName(pos.sourceFile.path)}${Trace.Separator}${pos.startLine + 1}"
    '{ new Trace(${ Expr(site) }) }
  }

  private def isSynthetic(using Quotes)(s: quotes.reflect.Symbol): Boolean = {
    import quotes.reflect.*
    s.flags.is(Flags.Synthetic) || s.isClassConstructor || s.isLocalDummy ||
      (s.flags.is(Flags.Macro) && s.owner.flags.is(Flags.Scala2x)) || (s.flags.is(Flags.Macro) && !s.flags.is(Flags.Inline))
  }

  private def nameOf(using Quotes)(s: quotes.reflect.Symbol): String = s.name.trim.stripSuffix("$")

  private def adjust(s: String): String =
    if (s.startsWith("<local ") && s.endsWith("$>")) s.stripSuffix("$>") + ">" else s

  /** sourcecode's `Enclosing`: the owners out from the call, each followed by `.` (a package or object), `#` (a class)
    * or a space (a val or def), synthetic ones left out. */
  private def enclosing()(using Quotes): String = {
    import quotes.reflect.*
    var current = Symbol.spliceOwner
    while (isSynthetic(current) || nameOf(current) == "ev") current = current.owner
    var path = List.empty[String]
    while (current != Symbol.noSymbol && current != defn.RootPackage && current != defn.RootClass) {
      if (!isSynthetic(current)) {
        val name = adjust(nameOf(current))
        val part =
          if (current.isValDef || current.isDefDef) name + " "
          else if (current.isPackageDef || current.moduleClass != Symbol.noSymbol) name + "."
          else if (current.isClassDef) name + "#"
          else name + "."
        path = part :: path
      }
      current = current.owner
    }
    path.mkString.dropRight(1)
  }
}
