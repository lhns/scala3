package dotty.tools
package languageserver

import java.io.{File, FileWriter, InputStream, OutputStream, PrintWriter}
import java.time.Instant
import java.util.concurrent.LinkedBlockingQueue

import com.github.plokhotnyuk.jsoniter_scala.core._
import Lsp._
import Lsp.given

/** Appends a timestamped line per dispatched RPC method to `.scalino-build/scalino-lsp.log`
 *  in the server's working directory (the editor's project root -- see
 *  `Main.runStdio`) -- a real log file the server writes itself, rather
 *  than relying on the editor to capture/display stderr (Zed, e.g., only
 *  surfaces a truncated snapshot of stderr on connection failure, useless
 *  for seeing what happened *before* things went wrong). Best-effort: if the
 *  file can't be opened (read-only cwd, etc.) logging is silently a no-op
 *  rather than a reason to fail startup. */
object Log {
  private val writer =
    try
      val file = new File(".scalino-build/scalino-lsp.log")
      if (file.exists())
        Some(new PrintWriter(new FileWriter(file, /* append = */ true), /* autoFlush = */ true))
      else None
    catch { case _: Throwable => None }

  def apply(msg: String): Unit =
    writer.foreach(w => w.println(s"[${Instant.now}] $msg"))
}

/** Run the Dotty Language Server: owns the actual JSON-RPC/LSP transport
 *  (stdio framing, request/notification dispatch, response encoding) and
 *  calls into the plain synchronous methods on `PcLanguageServer` (a thin
 *  layer over `scala3-presentation-compiler`, see its own doc comment).
 *
 *  No lsp4j: see `Lsp.scala`'s doc comment and docs/findings.md "JVM-free
 *  language server (LSP)" for why. The reader thread only frames messages
 *  and decodes the (method, id, raw params) envelope (`Lsp.IncomingEnvelope`)
 *  before handing off to a single worker thread that does the real
 *  (potentially slow) compiler work -- so a slow request never blocks the
 *  reader from noticing e.g. a new `didChange` or `exit`.
 */
object Main {

  private val InternalErrorCode = -32603
  private val RequestCancelledCode = -32800
  private val ContentModifiedCode = -32801

  /** Requests an editor re-sends for every document version (VS Code: after each keystroke).
   *  One still queued behind a later `didChange`/`didClose` of its document is answered with
   *  `ContentModified` instead of being computed: typing fast queued a full typecheck per
   *  keystroke for each of these, and the worker fell seconds behind (an apparent hang).
   *  Explicit user actions (definition, completion, rename, ...) are always computed unless
   *  the client cancels them. */
  private val PerVersionMethods = Set(
    "textDocument/semanticTokens/full",
    "textDocument/inlayHint",
    "textDocument/codeAction",
    "textDocument/documentHighlight")

  /** How long the server waits with no incoming message before shutting
   *  itself down (`System.exit(0)`, same path as an explicit `exit`
   *  notification). IDE clients (vscode-languageclient, Zed, Neovim's
   *  vim.lsp) all restart the process on the next editor action against a
   *  Scala buffer, so an idle server is safe to reap rather than leaving a
   *  hanging process around indefinitely. Override with
   *  `SCALINO_LSP_IDLE_TIMEOUT_MINUTES`; `0` disables the timeout. */
  private val IdleTimeoutMillis: Long = {
    val minutes =
      try Option(System.getenv("SCALINO_LSP_IDLE_TIMEOUT_MINUTES")).map(_.trim.toLong).getOrElse(30L)
      catch { case _: NumberFormatException => 30L }
    minutes * 60L * 1000L
  }

  def main(args: Array[String]): Unit = {
    args.toList match {
      case List("-stdio") =>
        val serverIn = System.in
        val serverOut = System.out
        // Redirect System.out/Console.out to stderr so any stray println
        // from deep in the compiler can't corrupt the LSP wire stream,
        // which is written directly to `serverOut` below instead.
        System.setOut(System.err)
        scala.Console.withOut(scala.Console.err) {
          runStdio(serverIn, serverOut)
        }
      case _ =>
        Console.err.println("Invalid arguments: expected \"-stdio\" or \"-client_command ...\"")
        System.exit(1)
    }
  }

  def runStdio(in: InputStream, out: OutputStream): Unit = {
    println("Starting server")
    Log("Starting server")

    val writeLock = new Object
    def writeFramed(bytes: Array[Byte]): Unit = writeLock.synchronized {
      val header = s"Content-Length: ${bytes.length}\r\n\r\n".getBytes("UTF-8")
      out.write(header)
      out.write(bytes)
      out.flush()
    }

    def sendResult(idRaw: Array[Byte], resultBytes: Array[Byte]): Unit =
      writeFramed(writeToArray(ResponseEnvelope(idRaw, resultBytes)))
    def sendError(idRaw: Array[Byte], message: String, code: Int = InternalErrorCode): Unit =
      writeFramed(writeToArray(ErrorEnvelope(idRaw, code, message)))
    def sendNotification(method: String, paramsBytes: Array[Byte]): Unit =
      writeFramed(writeToArray(NotificationEnvelope(method, paramsBytes)))
    // Error type = 1, see ShowMessageParams's doc comment (Lsp.scala) --
    // used below so a failed *notification* (didOpen/didChange/didClose,
    // none of which have a response channel to carry an error back on) is
    // still visible in the editor, not just logged to .scalino-build/scalino-lsp.log.
    def sendShowMessage(message: String): Unit =
      sendNotification("window/showMessage", writeToArray(ShowMessageParams(1, message))(using showMessageParamsCodec))

    val server = new PcLanguageServer((uri, diags) =>
      sendNotification("textDocument/publishDiagnostics", writeToArray(PublishDiagnosticsParams(uri, diags))))

    // A single worker thread does all the (potentially slow) compiler work,
    // strictly in the order requests/notifications were received -- matches
    // the previous DottyLanguageServer's own full serialization (never
    // supported concurrent compiler access either), but keeps the reader loop
    // itself always free to keep reading (e.g. so `exit`/`$/cancelRequest`
    // aren't stuck behind a slow `hover`).
    val queue = new LinkedBlockingQueue[Runnable]()
    val worker = new Thread(() => {
      while (true) {
        val task = queue.take()
        task.run()
      }
    })
    worker.setName("scalino-lsp-worker")
    worker.setDaemon(false) // keep the JVM alive for as long as there's real work queued or pending
    worker.start()

    @volatile var lastActivityMillis = System.currentTimeMillis()
    if (IdleTimeoutMillis > 0) {
      val idleChecker = new Thread(() => {
        while (true) {
          Thread.sleep(30000)
          val idleFor = System.currentTimeMillis() - lastActivityMillis
          if (idleFor >= IdleTimeoutMillis) {
            Log(s"idle for ${idleFor}ms >= ${IdleTimeoutMillis}ms, shutting down")
            System.exit(0)
          }
        }
      })
      idleChecker.setName("scalino-lsp-idle-checker")
      idleChecker.setDaemon(true) // never itself keeps the JVM alive; only reaps it
      idleChecker.start()
    }

    // Ids (raw JSON) of requests the client cancelled, recorded by the reader thread as soon as
    // `$/cancelRequest` arrives, so the worker skips them instead of computing them in turn.
    val cancelled = java.util.concurrent.ConcurrentHashMap.newKeySet[String]()
    // Per document URI: didChange/didClose notifications read but not yet applied by the worker.
    val queuedEdits = new java.util.concurrent.ConcurrentHashMap[String, Integer]()
    def docUri(env: IncomingEnvelope): String =
      try {
        val p = readFromArray(env.paramsRaw)(using documentSymbolParamsCodec)
        if (p == null || p.textDocument == null) null else p.textDocument.uri
      } catch { case _: Throwable => null }

    var inlayHintRefreshSupport = false
    var refreshRequestId = 0

    def handle(env: IncomingEnvelope): Unit = {
      val isRequest = env.idRaw != null
      val idKey = if (isRequest) new String(env.idRaw, "UTF-8") else null
      if (isRequest && cancelled.remove(idKey)) {
        Log(s"<- ${env.method} cancelled before it ran")
        sendError(env.idRaw, "Request cancelled", RequestCancelledCode)
        return
      }
      if (isRequest && PerVersionMethods(env.method)) {
        val uri = docUri(env)
        if (uri != null && queuedEdits.getOrDefault(uri, Integer.valueOf(0)).intValue > 0) {
          Log(s"<- ${env.method} skipped: document changed since")
          sendError(env.idRaw, "Content modified", ContentModifiedCode)
          return
        }
      }
      try {
        Log(s"-> ${env.method}")
        env.method match {
          case "initialize" =>
            val params = readFromArray(env.paramsRaw)(using initializeParamsCodec)
            inlayHintRefreshSupport = params.capabilities.getOrElse("workspace.inlayHint.refreshSupport", false)
            server.updateSettings(params.initializationOptions)
            val result = server.initialize(params.rootUri)
            sendResult(env.idRaw, writeToArray(result))
          case "initialized" => // no-op notification
          case "shutdown" =>
            sendResult(env.idRaw, "null".getBytes("UTF-8"))
          case "textDocument/didOpen" =>
            server.didOpen(readFromArray(env.paramsRaw)(using didOpenTextDocumentParamsCodec))
          case "textDocument/didChange" =>
            server.didChange(readFromArray(env.paramsRaw)(using didChangeTextDocumentParamsCodec))
          case "textDocument/didClose" =>
            server.didClose(readFromArray(env.paramsRaw)(using didCloseTextDocumentParamsCodec))
          case "workspace/didChangeConfiguration" =>
            val params = readFromArray(env.paramsRaw)(using didChangeConfigurationParamsCodec)
            if (server.updateSettings(params.settings) && inlayHintRefreshSupport) {
              // Hint toggles changed: ask the client to re-request inlay hints.
              refreshRequestId += 1
              writeFramed(s"""{"jsonrpc":"2.0","id":"scalino-refresh-$refreshRequestId","method":"workspace/inlayHint/refresh"}""".getBytes("UTF-8"))
            }
          case "textDocument/didSave" | "workspace/didChangeWatchedFiles" =>
            () // no-op notifications, matching the previous lsp4j-based implementation
          case null =>
            () // response to a server->client request (inlay hint refresh): nothing to do
          case "textDocument/completion" =>
            val params = readFromArray(env.paramsRaw)(using textDocumentPositionParamsCodec)
            sendResult(env.idRaw, writeToArray(server.completion(params)))
          case "textDocument/definition" =>
            val params = readFromArray(env.paramsRaw)(using textDocumentPositionParamsCodec)
            sendResult(env.idRaw, writeToArray(server.definition(params))(using locationListCodec))
          case "textDocument/references" =>
            val params = readFromArray(env.paramsRaw)(using referenceParamsCodec)
            sendResult(env.idRaw, writeToArray(server.references(params))(using locationListCodec))
          case "textDocument/rename" =>
            val params = readFromArray(env.paramsRaw)(using renameParamsCodec)
            sendResult(env.idRaw, writeToArray(server.rename(params)))
          case "textDocument/documentHighlight" =>
            val params = readFromArray(env.paramsRaw)(using textDocumentPositionParamsCodec)
            sendResult(env.idRaw, writeToArray(server.documentHighlight(params))(using documentHighlightListCodec))
          case "textDocument/hover" =>
            val params = readFromArray(env.paramsRaw)(using textDocumentPositionParamsCodec)
            server.hover(params) match {
              case Some(hover) => sendResult(env.idRaw, writeToArray(hover))
              case None => sendResult(env.idRaw, "null".getBytes("UTF-8"))
            }
          case "textDocument/documentSymbol" =>
            val params = readFromArray(env.paramsRaw)(using documentSymbolParamsCodec)
            sendResult(env.idRaw, writeToArray(server.documentSymbol(params))(using symbolInformationListCodec))
          case "workspace/symbol" =>
            val params = readFromArray(env.paramsRaw)(using workspaceSymbolParamsCodec)
            sendResult(env.idRaw, writeToArray(server.symbol(params))(using symbolInformationListCodec))
          case "textDocument/implementation" =>
            val params = readFromArray(env.paramsRaw)(using textDocumentPositionParamsCodec)
            sendResult(env.idRaw, writeToArray(server.implementation(params))(using locationListCodec))
          case "textDocument/signatureHelp" =>
            val params = readFromArray(env.paramsRaw)(using textDocumentPositionParamsCodec)
            sendResult(env.idRaw, writeToArray(server.signatureHelp(params)))
          case "textDocument/typeDefinition" =>
            val params = readFromArray(env.paramsRaw)(using textDocumentPositionParamsCodec)
            sendResult(env.idRaw, writeToArray(server.typeDefinition(params))(using locationListCodec))
          case "textDocument/prepareRename" =>
            val params = readFromArray(env.paramsRaw)(using textDocumentPositionParamsCodec)
            server.prepareRename(params) match {
              case Some(range) => sendResult(env.idRaw, writeToArray(range))
              case None => sendResult(env.idRaw, "null".getBytes("UTF-8"))
            }
          case "textDocument/selectionRange" =>
            val params = readFromArray(env.paramsRaw)(using selectionRangeParamsCodec)
            sendResult(env.idRaw, writeToArray(server.selectionRange(params))(using selectionRangeListCodec))
          case "textDocument/inlayHint" =>
            val params = readFromArray(env.paramsRaw)(using inlayHintParamsCodec)
            sendResult(env.idRaw, writeToArray(server.inlayHint(params))(using inlayHintListCodec))
          case "textDocument/semanticTokens/full" =>
            val params = readFromArray(env.paramsRaw)(using documentSymbolParamsCodec)
            sendResult(env.idRaw, writeToArray(server.semanticTokens(params)))
          case "textDocument/codeAction" =>
            val params = readFromArray(env.paramsRaw)(using codeActionParamsCodec)
            sendResult(env.idRaw, writeToArray(server.codeAction(params))(using codeActionListCodec))
          case other =>
            Log(s"<- $other UNSUPPORTED")
            if (isRequest) sendError(env.idRaw, s"Unsupported method: $other")
        }
        if (env.method != "shutdown") Log(s"<- ${env.method} ok")
      } catch {
        case t: Throwable =>
          Log(s"<- ${env.method} FAILED: ${t.getClass.getName}: ${t.getMessage}")
          t.printStackTrace()
          if (isRequest) sendError(env.idRaw, s"${t.getClass.getName}: ${t.getMessage}")
          else sendShowMessage(s"scalino-lsp: ${env.method} failed: ${t.getClass.getName}: ${t.getMessage}")
      } finally {
        // A cancel that arrived while the request ran (or for an id never seen) must not leak.
        if (isRequest) cancelled.remove(idKey)
      }
    }

    // -- Raw Content-Length-framed message reading ---------------------------
    def readHeaderLine(): String = {
      val sb = new StringBuilder
      var c = in.read()
      while (c != -1 && c != '\n') {
        if (c != '\r') sb.append(c.toChar)
        c = in.read()
      }
      if (c == -1 && sb.isEmpty) null else sb.toString
    }
    def readFramedBody(): Array[Byte] = {
      var contentLength = -1
      var line = readHeaderLine()
      while (line != null && line.nonEmpty) {
        val idx = line.indexOf(':')
        if (idx >= 0 && line.substring(0, idx).trim.equalsIgnoreCase("Content-Length"))
          contentLength = line.substring(idx + 1).trim.toInt
        line = readHeaderLine()
      }
      if (line == null || contentLength < 0) null
      else {
        val buf = new Array[Byte](contentLength)
        var off = 0
        while (off < contentLength) {
          val n = in.read(buf, off, contentLength - off)
          if (n < 0) throw new java.io.EOFException("stdin closed mid-message")
          off += n
        }
        buf
      }
    }

    var running = true
    while (running) {
      val body =
        try readFramedBody()
        catch { case _: java.io.EOFException => null }
      if (body == null) {
        running = false
      } else {
        val env =
          try readFromArray(body)(using incomingEnvelopeCodec)
          catch {
            case t: Throwable =>
              Log(s"<- (unparseable message) FAILED: ${t.getClass.getName}: ${t.getMessage}")
              null
          }
        if (env != null) {
          lastActivityMillis = System.currentTimeMillis()
          if (env.method == "exit") {
            Log("-> exit")
            System.exit(0)
          } else if (env.method == "$/cancelRequest") {
            try {
              val p = readFromArray(env.paramsRaw)(using cancelParamsCodec)
              // Cancels of requests already answered are never removed by the worker; ids are
              // tiny, but don't let a long session grow the set without bound.
              if (cancelled.size > 10000) cancelled.clear()
              if (p != null && p.idRaw != null) cancelled.add(new String(p.idRaw, "UTF-8"))
            } catch { case _: Throwable => () }
          } else if (env.method == "textDocument/didChange" || env.method == "textDocument/didClose") {
            val uri = docUri(env)
            if (uri != null) queuedEdits.merge(uri, Integer.valueOf(1), (a: Integer, b: Integer) => Integer.valueOf(a.intValue + b.intValue))
            queue.put { () =>
              try handle(env)
              finally if (uri != null) queuedEdits.computeIfPresent(uri, (_: String, n: Integer) => if (n.intValue <= 1) null else Integer.valueOf(n.intValue - 1))
            }
          } else {
            queue.put(() => handle(env))
          }
        }
      }
    }
  }
}
