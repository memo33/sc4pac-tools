package io.github.memo33
package sc4pac

import zio.*
import zio.test.*
import zio.http.{Client, Body, URL, Response, Request, Handler, ChannelEvent, WebSocketFrame, Header, Headers, Form, Method, Cookie}
import zio.Config.Secret
import upickle.default as UP
import ujson.Obj

import JsonData as JD
import cli.Commands.ServerOptions
import sc4pac.test.FileServer
import sc4pac.api.{TokenService, InmemoryTokenService, Token}

object ApiSpecZIO extends ZIOSpecDefault {

  /** Creates a temporary profiles directory which is removed when the Scope is closed. */
  val profilesDirLayer: ZLayer[Any, Throwable, ProfilesDir] =
    ZLayer.scoped(
      ZIO.acquireRelease(ZIO.attemptBlockingIO {
        ProfilesDir(os.temp.dir(os.pwd / "target", prefix = "test-tmp"))
      })(profilesDir => ZIO.attemptBlockingIO {
        os.remove.all(profilesDir.path)
      }.orDie)
    )

  private var injectError: Task[Unit] = ZIO.unit
  private var disallowSymLinking: Boolean = false
  val testFileSystemLayer: ZLayer[Any, Throwable, service.FileSystem] =
    ZLayer.succeed(new service.FileSystem {
      override def injectErrorInTest = injectError
      override def createSymLink(link: os.Path, dest: os.FilePath): Unit =
        if (!disallowSymLinking) super.createSymLink(link, dest)
        else throw new java.io.IOException("Creating symlink not allowed during this test")
    })

  class TestConfig(val clientSecret: Secret, val clientSecretWeb: Secret, val token: Ref[Option[Secret]], val tokenWeb: Ref[Option[Token]])
  val testConfigLayer: ULayer[TestConfig] =
    ZLayer.scoped(for {
      clientSecret     <- TokenService.generateSecureToken(short = false)
      clientSecretWeb  <- TokenService.generateSecureToken(short = true)  // for cookie-based tests
      token            <- Ref.make(Option.empty[Secret])
      tokenWeb         <- Ref.make(Option.empty[Token])
    } yield TestConfig(clientSecret = clientSecret, clientSecretWeb = clientSecretWeb, token = token, tokenWeb = tokenWeb))

  val tokenServiceLayer: RLayer[TestConfig & ProfilesDir, TokenService] =
    ZLayer.scoped(for {
      profilesDir        <- ZIO.service[ProfilesDir]
      initialCredentials <- ZIO.serviceWithZIO[TestConfig](cfg => Ref.make(Set(
                              zio.http.Credentials(Constants.sc4pacGuiClientId, cfg.clientSecret),
                              zio.http.Credentials(Constants.sc4pacGuiClientId, cfg.clientSecretWeb),
                            )))
      tokenStore <- Ref.make(Map.empty[api.Token, Set[api.AuthScope]])
    } yield InmemoryTokenService(initialCredentials, tokenStore, profilesDir))

  /** Launches an API server for the duration of the Scope. */
  val serverLayer: zio.ZLayer[ProfilesDir & service.FileSystem & Integrity & TokenService & api.ProfileRepo & ProfileStorage, Throwable, ServerOptions] =
    zio.ZLayer.scoped(
      for {
        profilesDir  <- ZIO.service[ProfilesDir]
        options      =  ServerOptions(
                          port = scala.util.Random.between(50000, 60000),
                          profilesDir = profilesDir.path.toString,
                          autoShutdown = false,
                          indent = 1,
                        )
        // We create this layer here instead of in input environment to circumvent problems with non-live clock of `testEnvironment`.
        // (Consider adding `++ zio.ZLayer.succeed(Clock.ClockLive)` in case it still causes problems here.)
        fiber        <- cli.Commands.Server.serve(options, webAppDir = None)
                          .provideSomeLayer(
                            testEnvironment
                            >>> TestConsole.silent
                            >+> zio.ZLayer.fromFunction((console: zio.Console) => CliLogger(Some(console)))
                            >+> Fetcher.live)
        _            <- ZIO.addFinalizerExit(exitVal => ZIO.succeed {
                          println(s"...Sc4pac server on port ${options.port} has been shut down: $exitVal")
                        })
      } yield options
    )

  val fileServerLayer: ZLayer[Any, Nothing, FileServer] =
    FileServer.serve(os.pwd / "channel-testing" / "json", port = 8090)  // TODO port is hardcoded in ./channel-testing/ files

  val setFileServerChannel: ZIO[FileServer & JD.ProfileData & ServerOptions & Client & TestConfig, Throwable, Unit] =
    for {
      port      <- ZIO.serviceWith[FileServer](_.port)
      profileId <- ZIO.serviceWith[JD.ProfileData](_.id)
      resp      <- postEndpoint(s"channels.set?profile=$profileId", jsonBody(Seq(s"http://localhost:$port/")))
      _         <- ZIO.whenDiscard(resp.status.code != 200)(ZIO.fail(AssertionError(s"/channels.set responded with ${resp.status.code}")))
    } yield ()

  val currentProfileLayer: zio.ZLayer[ServerOptions & Client & TestConfig, Throwable, JD.ProfileData] =
    ZLayer(
      for {
        profilesList <- getEndpoint("profiles.list").flatMap(resp => parseBody[api.ProfilesList](resp.body))
        id <- ZIO.getOrFail(profilesList.currentProfileId)
        profile <- ZIO.getOrFail(profilesList.profiles.find(_.id == id))
      } yield profile.toProfileData
    )

  def withTestResultRef[R](test: RIO[R & Ref[TestResult], Unit]): RIO[R, TestResult] = {
    val emptyTestResultRefLayer: ZLayer[Any, Nothing, Ref[TestResult]] = ZLayer(Ref.make(TestResult.allSuccesses(Nil)))
    test.foldZIO(
      // In case of exception, check if preliminary assertions already failed.
      // If so, return the partial test result ("fail early"), as the output is
      // likely more useful than the err.
      failure = (err: Throwable) =>
        ZIO.serviceWithZIO[Ref[TestResult]](_.get).flatMap(partialResult =>
          if (partialResult.isFailure) ZIO.succeed(partialResult) else ZIO.fail(err)
        ),
      success = (_: Unit) => ZIO.serviceWithZIO[Ref[TestResult]](_.get),
    ).provideSomeLayer(emptyTestResultRefLayer)
  }

  /** Adds an assert to the mutable reference */
  def addTestResult(assert: TestResult): ZIO[Ref[TestResult], Nothing, Unit] =
    ZIO.serviceWithZIO[Ref[TestResult]](_.update(_ && assert))

  def jsonBody[A : UP.Writer](data: A): Body =
    Body.fromChunk(zio.Chunk.fromArray(UP.writeToByteArray(data)), zio.http.MediaType.application.json)

  def parseBody[A : UP.Reader](body: Body) =
    body.asArray.flatMap(bytes => ZIO.attempt { UP.read[A](bytes) })
      .catchSome { case _: ujson.ParseException => body.asString.flatMap(s => ZIO.fail(Exception(s"Unexpected body: `$s`"))) }

  // Asserts that response is 200 (stored in Ref) and parses the body. */
  def getBody200[A : UP.Reader](response: Response): RIO[Ref[TestResult], A] =
    for {
      _    <- addTestResult(assertTrue(response.status.code == 200))
      data <- parseBody[A](response.body)
    } yield data

  def isOk200(response: Response): RIO[Ref[TestResult], Unit] =
    for {
      data <- getBody200[ujson.Value](response)
      _    <- addTestResult(assertTrue(data == jsonOk))
    } yield ()

  def is401(response: Response): RIO[Ref[TestResult], Unit] =
    addTestResult(assertTrue(response.status.code == 401))

  def endpoint(path: String): RIO[ServerOptions, URL] =
    ZIO.serviceWith[ServerOptions](options => URL.empty.absolute(zio.http.Scheme.HTTP, "localhost", options.port) / path)

  def postEndpoint(path: String, body: Body): RIO[ServerOptions & Client & TestConfig, Response] =
    for {
      url <- endpoint(path)
      token <- ZIO.serviceWithZIO[TestConfig](_.token.get.map(_.get))
      resp <- Client.batched(Request.post(url, body).addHeader(Header.Authorization.Bearer(token)))
    } yield resp

  def getEndpoint(path: String): RIO[ServerOptions & Client & TestConfig, Response] =
    for {
      url <- endpoint(path)
      token <- ZIO.serviceWithZIO[TestConfig](_.token.get.map(_.get))
      resp <- Client.batched(Request.get(url).addHeader(Header.Authorization.Bearer(token)))
    } yield resp

  val jsonOk = Obj("$type" -> "/result", "ok" -> true)

  // def makeChannel(packages: Seq[JD.PackageAsset]) =
  //   for {
  //     channel <- YamlChannelBuilder().result(packages).provideSomeLayer(ZLayer.succeed(JD.Channel.Info(channelLabel = Some("Test-Channel"), metadataSourceUrl = None)))
  //   } yield channel

  val removeAll: RIO[JD.ProfileData & ServerOptions & Client & TestConfig, Unit] =
    for {
      id   <- ZIO.serviceWith[JD.ProfileData](_.id)
      resp <- getEndpoint(s"plugins.added.list?profile=$id")
      pkgs <- parseBody[Seq[String]](resp.body)
      resp <- postEndpoint(s"plugins.remove?profile=$id", jsonBody(pkgs))
      _    <- ZIO.whenDiscard(resp.status.code != 200)(ZIO.fail(AssertionError(s"/plugins.remove responded with ${resp.status.code}")))
    } yield ()

  def remove(pkg: String): RIO[JD.ProfileData & ServerOptions & Client & TestConfig, Unit] =
    for {
      id   <- ZIO.serviceWith[JD.ProfileData](_.id)
      resp <- postEndpoint(s"plugins.remove?profile=$id", jsonBody(Seq(pkg)))
      _    <- ZIO.whenDiscard(resp.status.code != 200)(ZIO.fail(AssertionError(s"/plugins.remove responded with ${resp.status.code}")))
    } yield ()

  def add(pkg: String): RIO[JD.ProfileData & ServerOptions & Client & TestConfig, Unit] =
    for {
      id   <- ZIO.serviceWith[JD.ProfileData](_.id)
      resp <- postEndpoint(s"plugins.add?profile=$id", jsonBody(Seq(pkg)))
      _    <- ZIO.whenDiscard(resp.status.code != 200)(ZIO.fail(AssertionError(s"/plugins.add responded with ${resp.status.code}")))
    } yield ()

  def reinstall(pkg: String): RIO[JD.ProfileData & ServerOptions & Client & TestConfig, Unit] =
    for {
      id   <- ZIO.serviceWith[JD.ProfileData](_.id)
      resp <- postEndpoint(s"plugins.reinstall?profile=$id", jsonBody(Seq(pkg)))
      _    <- ZIO.whenDiscard(resp.status.code != 200)(ZIO.fail(AssertionError(s"/plugins.reinstall responded with ${resp.status.code}")))
    } yield ()

  val update: RIO[JD.ProfileData & ServerOptions & Client & Ref[TestResult] & TestConfig, Unit] =
    for {
      id   <- ZIO.serviceWith[JD.ProfileData](_.id)
      _    <- wsEndpoint(s"update?profile=$id",
                respond = respondYes,
                filter = msg => msg.json("$type").str.startsWith("/result"),
                checkMessages = queue => (for {
                  _  <- queue.take.flatMap(f => addTestResult(assertTrue(f.json == jsonOk)))
                } yield ()),
              )
    } yield ()

  def takeUntil[A](queue: Queue[A])(predicate: A => Boolean): UIO[(Seq[A], A)] =
    ZIO.iterate(List.empty[A])(cont = !_.headOption.exists(predicate)) {
      buf => queue.take.map(_ :: buf)
    }
    .map { buf => (buf.tail.reverse, buf.head) }

  class MsgFrame(val msg: api.Message, val json: ujson.Value)

  def expectMessages(queue: Queue[MsgFrame])(typeOrJson: (String | ujson.Value)*): ZIO[Ref[TestResult], Throwable, Unit] =
    ZIO.foreachDiscard(typeOrJson) {
      case msgType: String => queue.take.flatMap(f => addTestResult(assertTrue(f.json("$type").str == msgType)))
      case json: ujson.Value => queue.take.flatMap(f => addTestResult(assertTrue(f.json == json)))
    }

  /** Calls a websocket endpoint, allowing to verify messages against
    * expectations:
    * - `respond`: handle prompt messages with desired responses
    * - `filter`: ignore some messages before passing them to `checkMessages`
    * - `checkMessages`: an effect to verify all the messages after filtering satisfy expectations.
    *
    * If this hangs, then `checkMessages` might wait for taking too many messages from the queue.
    */
  def wsEndpoint(
    path: String,
    respond: PartialFunction[api.PromptMessage, RIO[Ref[TestResult], api.ResponseMessage]],
    filter: MsgFrame => Boolean = _ => true,
    checkMessages: Queue[MsgFrame] => ZIO[Ref[TestResult], Throwable, Unit] /*= _ => ZIO.unit*/,
  ): ZIO[ServerOptions & Client & Ref[TestResult] & TestConfig, Throwable, Response] =
    ZIO.scoped(for {
      url      <- endpoint(path).map(_.scheme(zio.http.Scheme.WS))
      promise  <- Promise.make[Throwable, Unit]  // abnormal exit of websocket channel
      queue    <- Queue.unbounded[MsgFrame]
      token    <- ZIO.serviceWithZIO[TestConfig](_.token.get.map(_.get))
      // _        <- ZIO.addFinalizerExit(exitVal => ZIO.succeed(println(s"websocket: scope closed: $exitVal")))
      resp     <- Handler.webSocket { channel =>
                    channel.receiveAll {
                      case ChannelEvent.Read(WebSocketFrame.Text(text)) =>
                        for {
                          json <- JsonIo.read[ujson.Value](text)
                          msg  <- JsonIo.read[api.Message](text)
                          frame = MsgFrame(msg, json)
                          _    <- ZIO.whenDiscard(filter(frame))(queue.offer(frame))
                          _    <- msg match {
                                    case msg: api.PromptMessage =>
                                      if (respond.isDefinedAt(msg)) {
                                        respond(msg).flatMap { response =>
                                          channel.send(ChannelEvent.Read(WebSocketFrame.Text(UP.write(response))))
                                        }
                                      } else {
                                        val errMsg = s"Partial function `respond` is not defined for prompt message: $msg"
                                        Console.printLine(errMsg).zipRight(ZIO.fail(AssertionError(errMsg)))
                                      }
                                    case _ => ZIO.unit
                                  }
                        } yield ()
                      case event => ZIO.unit  // Console.printLine(s"websocket: unexpected event: $event")
                    }.zipRight(channel.shutdown)
                      .onExit {
                        case zio.Exit.Failure(cause) => promise.failCause(cause)
                        case zio.Exit.Success(_) => promise.succeed(())
                      }
                  }.connect(url, zio.http.Headers(Header.Authorization.Bearer(token)))
      _        <- addTestResult(assertTrue(resp.status.code == 101))  // switching protocol: upgrade to websocket
      _        <- promise.await.raceWith(checkMessages(queue))(
                    leftDone = (exitVal, fiberRight) => exitVal match {
                      case Exit.Success(_) =>
                        fiberRight.await.timeoutFail
                          (AssertionError("Timeout in checkMessages: possibly waiting for too many websocket messages"))
                          (5.seconds)
                        .zipLeft(fiberRight.interrupt)
                      case Exit.Failure(cause) => fiberRight.interrupt.zipRight(ZIO.refailCause(cause))
                    },
                    rightDone = (exitVal, fiberLeft) => exitVal match {
                      case Exit.Success(_) =>
                        fiberLeft.await.timeoutFail
                          (AssertionError("Timeout in websocket respond: possibly not answering some websocket prompt messages"))
                          (5.seconds)
                        .zipRight(fiberLeft.interrupt)
                      case Exit.Failure(cause) => fiberLeft.interrupt.zipRight(ZIO.refailCause(cause))
                    },
                  ) *>
                  ZIO.unlessZIODiscard(queue.isEmpty)(
                    queue.take.flatMap(f => ZIO.fail(AssertionError(s"Websocket messages have not been fully consumed. Next message = ${f.json}")))
                  ) *>
                  queue.shutdown
    } yield resp)

  val respondYes: PartialFunction[api.PromptMessage, RIO[Any, api.ResponseMessage]] = {
    case msg: api.PromptMessage.InitialArgumentsForUpdate => ZIO.succeed(msg.responses("Default"))
    case msg: api.PromptMessage.ConfirmRemoveUnresolvablePackages => ZIO.succeed(msg.responses("Yes"))
    case msg: api.PromptMessage.ConfirmUpdatePlan => ZIO.succeed(msg.responses("Yes"))
    case msg: api.PromptMessage.ConfirmInstallation => ZIO.succeed(msg.responses("Yes"))
    case msg: api.PromptMessage.ConfirmInstallingDlls => ZIO.succeed(msg.responses("Yes"))
    case msg: api.PromptMessage.ConfirmIniManualEdit => ZIO.succeed(msg.responses("Yes"))
    case msg: api.PromptMessage.ConfirmInstallingScripts => ZIO.succeed(msg.responses("Yes"))
  }

  def spec = suite[Spec[ProfilesDir & ServerOptions & Client & TestConfig, Throwable]]("ApiSpecZIO")(
    suite("/auth/token") {
      def doAuthTest(useCookie: Boolean) =
        for {
          url <- endpoint("auth/token")
          req =  Request.post(url = url, body = Body.fromURLEncodedForm(Form.fromStrings("grant_type" -> (if (useCookie) "client_credentials_cookie_sc4pac" else "client_credentials"))))
        } yield Chunk(
          test("unauthorized") {
            withTestResultRef(for {
              resp         <- Client.batched(req)
              data         <- parseBody[ujson.Value](resp.body)
              _            <- addTestResult(assertTrue(
                                resp.status.code == 401,
                                data("error").str == api.TokenEndpointError.invalid_client.toString,
                                resp.headers.exists(_.headerName == "www-authenticate"),
                              ))
            } yield ())
          },
          test("incorrect credentials") {
            withTestResultRef(for {
              resp         <- Client.batched(req.addHeader(Header.Authorization.Basic(Constants.sc4pacGuiClientId, "incorrect-secret")))
              data         <- parseBody[ujson.Value](resp.body)
              _            <- addTestResult(assertTrue(resp.status.code == 400, data("error").str == api.TokenEndpointError.invalid_grant.toString))
            } yield ())
          },
          test("correct credentials") {
            withTestResultRef(for {
              clientSecret <- ZIO.serviceWith[TestConfig](cfg => if (useCookie) cfg.clientSecretWeb else cfg.clientSecret)
              resp         <- Client.batched(req.addHeader(Header.Authorization.Basic(Constants.sc4pacGuiClientId, clientSecret)))
              data         <- parseBody[ujson.Value](resp.body)
              _            <- addTestResult(assertTrue(
                                resp.status.code == 200,
                                data("token_type").str.toLowerCase == "bearer",
                                data(if (useCookie) "csrf_token" else "access_token").str.nonEmpty,
                                api.AuthScope.parse(data("scope").str).is(_.some) == api.AuthScope.all,
                              ))
              cookieOpt    =  resp.header(Header.SetCookie).map(_.value)
              _            <- addTestResult(assertTrue(cookieOpt.nonEmpty == useCookie))
              _            <- ZIO.foreach(cookieOpt)(cookie => addTestResult(assertTrue(
                                cookie.name == Constants.accessTokenCookieName(hostPrefix = true),  // unless --cookie-secure=false
                                cookie.path.is(_.some).toString == "/",
                                cookie.isSecure,  // unless --cookie-secure=false
                                cookie.isHttpOnly,
                                cookie.sameSite.is(_.some) == Cookie.SameSite.Strict,
                              )))
              _            <- ZIO.serviceWithZIO[TestConfig] { cfg =>  // store obtained token for use in all subsequent API tests
                                if (!useCookie) cfg.token.set(Some(Secret(data("access_token").str)))
                                else cfg.tokenWeb.set(Some(Token(
                                  accessToken = Secret(cookieOpt.get.content),
                                  csrf = Some(Secret(data("csrf_token").str)),
                                )))
                              }
            } yield ())
          },
          test("re-using credentials not allowed") {
            withTestResultRef(for {
              clientSecret <- ZIO.serviceWith[TestConfig](cfg => if (useCookie) cfg.clientSecretWeb else cfg.clientSecret)
              resp         <- Client.batched(req.addHeader(Header.Authorization.Basic(Constants.sc4pacGuiClientId, clientSecret)))
              data         <- parseBody[ujson.Value](resp.body)
              _            <- addTestResult(assertTrue(resp.status.code == 400, data("error").str == api.TokenEndpointError.invalid_grant.toString))
            } yield ())
          },
        )
      Chunk(
        suite("desktop") {
          doAuthTest(useCookie = false)
        },
        suite("web") {
          doAuthTest(useCookie = true)
        },
      )
    },

    suite("/server.status") {  // includes test for correct and incorrect authentication using access token or cookie+csrf
      enum TokenType { case Correct, Incorrect, Absent }
      import TokenType.*
      Chunk(false, true).map { isWeb =>
        def doAuthMatrixTest(bearerType: TokenType, cookieType: TokenType) =
          test(s"(token=$bearerType, cookie=$cookieType)") {
            withTestResultRef(for {
              tokenOpt   <- bearerType match {
                              case Correct => ZIO.serviceWithZIO[TestConfig](cfg => if (!isWeb) cfg.token.get.map(_.get) else cfg.tokenWeb.get.map(_.get.csrf.get)).map(Some(_))
                              case Incorrect => ZIO.succeed(Some(Secret("incorrect-bearer-token")))
                              case Absent => ZIO.succeed(Option.empty[Secret])
                            }
              cookieOpt  <- cookieType match {
                              case Correct => ZIO.serviceWithZIO[TestConfig](cfg => cfg.tokenWeb.get.map(_.get.accessToken)).map(Some(_))
                              case Incorrect => ZIO.succeed(Some(Secret("incorrect-cookie")))
                              case Absent => ZIO.succeed(Option.empty[Secret])
                            }
              url  <- endpoint("server.status")
              resp <- Client.batched(Request.get(url)
                        .addHeaders(Headers(tokenOpt.map(token => Header.Authorization.Bearer(token.stringValue))))
                        .addHeaders(Headers(cookieOpt.map(cookie => Header.Cookie(NonEmptyChunk(Cookie.Request(name = Constants.accessTokenCookieName(hostPrefix = true), content = cookie.stringValue))))))
                      )
              _    <- addTestResult(assertTrue(
                        resp.status.code == (if (bearerType == Correct && (!isWeb || cookieType == Correct)) 200 else 401),
                      ))
              _    <- ZIO.whenDiscard(resp.status.code == 200)(for {
                        data <- parseBody[api.ServerStatus](resp.body)
                        _    <- addTestResult(assertTrue(data.sc4pacVersion == cli.BuildInfo.version))
                      } yield ())
            } yield ())
          }
        if (!isWeb)
          suite("desktop") {
            Chunk(
              doAuthMatrixTest(bearerType = Correct, cookieType = Absent),
              doAuthMatrixTest(bearerType = Correct, cookieType = Incorrect),
              doAuthMatrixTest(bearerType = Incorrect, cookieType = Absent),
              doAuthMatrixTest(bearerType = Absent, cookieType = Absent),
            )
          }
        else
          suite("web") {
            Chunk(
              doAuthMatrixTest(bearerType = Correct, cookieType = Correct),
              doAuthMatrixTest(bearerType = Correct, cookieType = Incorrect),
              doAuthMatrixTest(bearerType = Correct, cookieType = Absent),
              doAuthMatrixTest(bearerType = Incorrect, cookieType = Correct),
              doAuthMatrixTest(bearerType = Incorrect, cookieType = Incorrect),
              doAuthMatrixTest(bearerType = Incorrect, cookieType = Absent),
              doAuthMatrixTest(bearerType = Absent, cookieType = Correct),
              doAuthMatrixTest(bearerType = Absent, cookieType = Incorrect),
              doAuthMatrixTest(bearerType = Absent, cookieType = Absent),
            )
          }
      }
    },

    suite("settings") {
      Chunk(
        test("/settings.all.get") {
          for {
            resp <- getEndpoint("settings.all.get")
            data <- parseBody[ujson.Value](resp.body)
          } yield assertTrue(resp.status.code == 200, data == Obj())
        },
        test("/settings.all.set") {
          val dummySettings = Obj("a" -> 1, "b" -> Obj("c" -> 3, "d" -> Seq(4, 5)))
          withTestResultRef(for {
            _    <- postEndpoint("settings.all.set", jsonBody(dummySettings)).flatMap(isOk200)
            data <- getEndpoint("settings.all.get").flatMap(getBody200[ujson.Value])
            _    <- addTestResult(assertTrue(data == dummySettings))
          } yield ())
        },
      )
    },

    suite("profiles")(
      test("/profiles.list") {
        for {
          resp <- getEndpoint("profiles.list")
          data <- parseBody[api.ProfilesList](resp.body)
          profilesDir <- ZIO.service[ProfilesDir]
        } yield assertTrue(
          resp.status.code == 200,
          data.profiles.isEmpty,
          data.currentProfileId == None,
          data.profilesDir == profilesDir.path.toNIO,
        )
      },
      test("/profiles.add") {
        val name = s"Test-Profile 🐛 ${scala.util.Random.between(1000, 10000)}"
        withTestResultRef(for {
          profile  <- postEndpoint("profiles.add", jsonBody(Obj("name"-> name))).flatMap(getBody200[JD.ProfileData])
          _        <- addTestResult(assertTrue(profile.id == "1", profile.name == name))
          data     <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _        <- addTestResult(assertTrue(data.profiles.map(_.toProfileData) == Seq(profile), data.currentProfileId.is(_.some) == profile.id))
          profile2 <- postEndpoint("profiles.add", jsonBody(Obj("name"-> s"$name~"))).flatMap(getBody200[JD.ProfileData])
          _        <- addTestResult(assertTrue(profile2.id == "2", profile2.name == s"$name~"))
          data     <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _        <- addTestResult(assertTrue(data.profiles.map(_.toProfileData) == Seq(profile, profile2), data.currentProfileId.is(_.some) == profile2.id))
        } yield ())
      },
      test("/profiles.switch") {
        withTestResultRef(for {
          data   <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(
                      data.profiles.exists(_.id == "1"),
                      !data.profiles.exists(_.id == "42"),
                      data.currentProfileId.is(_.some) != "1",
                    ))
          resp   <- postEndpoint("profiles.switch", jsonBody(Obj("id" -> "42")))
          _      <- addTestResult(assertTrue(resp.status.code == 400))
          data2  <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(data2 == data))
          _      <- postEndpoint("profiles.switch", jsonBody(Obj("id" -> "1"))).flatMap(isOk200)
          data   <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(data.currentProfileId.is(_.some) == "1"))
          _      <- addTestResult(assertTrue(data.profiles.forall(_.pluginsRoot == null)))
          data   <- getEndpoint("profiles.list?includePlugins").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(data.profiles.forall(_.pluginsRoot == null)))  // as profiles are not initialized yet
        } yield ())
      },
      test("/profiles.rename") {
        withTestResultRef(for {
          data   <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(
                      data.profiles.exists(_.id == "2"),
                      !data.profiles.exists(_.id == "42"),
                    ))
          resp   <- postEndpoint("profiles.rename", jsonBody(Obj("id" -> "42", "name" -> "nonexistent")))
          _      <- addTestResult(assertTrue(resp.status.code == 400))
          data2  <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(data2 == data))
          name2  =  "Profile2-Renamed"
          _      <- postEndpoint("profiles.rename", jsonBody(Obj("id" -> "2", "name" -> name2))).flatMap(isOk200)
          data   <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(data.profiles.find(_.id == "2").is(_.some).name == name2))
        } yield ())
      },
      test("/profiles.remove") {
        withTestResultRef(for {
          data   <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(
                      data.profiles.exists(_.id == "2"),
                      !data.profiles.exists(_.id == "42"),
                    ))
          resp   <- postEndpoint("profiles.remove", jsonBody(Obj("id" -> "42")))
          _      <- addTestResult(assertTrue(resp.status.code == 400))
          data2  <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(data2 == data))
          subdir <- ZIO.serviceWith[ProfilesDir](_.path / "2" / "subfolder")
          _      <- ZIO.attemptBlockingIO(os.makeDir.all(subdir))
          resp   <- postEndpoint("profiles.remove", jsonBody(Obj("id" -> "2")))
          data   <- parseBody[ujson.Value](resp.body)
          exists <- ZIO.attemptBlockingIO(os.exists(subdir))
          _      <- addTestResult(assertTrue(
                      resp.status.code == 500,
                      data("$type").str == "/error/file-access-denied",
                      exists,
                    ))
          _      <- ZIO.attemptBlockingIO(Sc4pac.removeAllForcibly(subdir))
          _      <- postEndpoint("profiles.remove", jsonBody(Obj("id" -> "2"))).flatMap(isOk200)
          data   <- getEndpoint("profiles.list").flatMap(getBody200[api.ProfilesList])
          _      <- addTestResult(assertTrue(
                      data.profiles.exists(_.id != "2"),
                      !os.exists(subdir),
                      !os.exists(subdir / os.up),
                      os.exists(subdir / os.up / os.up),
                    ))
        } yield ())
      },
    ),

    suite("profile")(ZIO.serviceWith[JD.ProfileData](_.id).map { (profileId: String) =>
      Chunk(
        test("/profile.read") {
          withTestResultRef(for {
            resp   <- getEndpoint(s"profile.read?profile=$profileId")
            _      <- addTestResult(assertTrue(resp.status.code == 409))  // not initialized
            data   <- parseBody[api.ErrorMessage.ProfileNotInitialized](resp.body)
            _      <- addTestResult(assertTrue(data.platformDefaults.contains("plugins"), data.platformDefaults.contains("cache"), data.platformDefaults.contains("temp")))
          } yield ())
        },
        test("/profile.init") {
          withTestResultRef(for {
            config <- ZIO.serviceWith[ServerOptions](options => Obj(
                        "plugins" -> (os.Path(options.profilesDir) / profileId / "plugins").toString,
                        "cache" -> (os.Path(options.profilesDir) / profileId / "cache").toString,
                        "temp" -> "../temp",
                      ))
            data   <- postEndpoint(s"profile.init?profile=$profileId", jsonBody(config)).flatMap(getBody200[ujson.Value])
            _      <- addTestResult(assertTrue(data == Obj(
                        "pluginsRoot" -> "plugins", "cacheRoot" -> "cache", "tempRoot" -> "../temp",  // relative paths only when inside profiles directory
                        "variant" -> Obj(), "channels" -> Constants.defaultChannelUrls.map(_.toString),
                      )))
            resp   <- postEndpoint(s"profile.init?profile=$profileId", jsonBody(config))
            _      <- addTestResult(assertTrue(resp.status.code == 409))  // already initialized
            data2  <- getEndpoint(s"profile.read?profile=$profileId").flatMap(getBody200[ujson.Value])
            _      <- addTestResult(assertTrue(data2 == data))
          } yield ())
        },
        test("/profiles.list?includePlugins") {
          withTestResultRef(for {
            data   <- getEndpoint("profiles.list?includePlugins").flatMap(getBody200[api.ProfilesList])
            _      <- addTestResult(assertTrue(data.profiles.exists(_.pluginsRoot != null)))
          } yield ())
        },

        suite("channels")(
          test("/channels.list") {
            withTestResultRef(for {
              data <- getEndpoint(s"channels.list?profile=$profileId").flatMap(getBody200[Seq[String]])
              _    <- addTestResult(assertTrue(data == Constants.defaultChannelUrls.map(_.toString)))
            } yield ())
          },
          test("/channels.set") {
            val dummyChannels = Seq(
              "https://example.org/channel1",  // trailing slash is added
              "https://example.org/channel2/",
              "https://example.org/channel3.yaml",
              "https://example.org/channel3.yaml",  // duplicates are removed
              "file:///local/channel4/",
              "file:///C:/local/channel5.yaml",
            )
            withTestResultRef(for {
              resp <- postEndpoint(s"channels.set?profile=$profileId", jsonBody(Seq(":::")))
              _    <- addTestResult(assertTrue(resp.status.code == 400))
              _    <- postEndpoint(s"channels.set?profile=$profileId", jsonBody(dummyChannels)).flatMap(isOk200)
              data <- getEndpoint(s"channels.list?profile=$profileId").flatMap(getBody200[Seq[String]])
              _    <- addTestResult(assertTrue(data == dummyChannels.updated(0, s"${dummyChannels(0)}/").distinct))
              _    <- postEndpoint(s"channels.set?profile=$profileId", jsonBody(Seq.empty[String])).flatMap(isOk200)
              data <- getEndpoint(s"channels.list?profile=$profileId").flatMap(getBody200[Seq[String]])
              _    <- addTestResult(assertTrue(data == Constants.defaultChannelUrls.map(_.toString)))
            } yield ())
          },
          test("/channels.stats") {
            withTestResultRef[FileServer & JD.ProfileData & ServerOptions & Client & TestConfig](for {
              _    <- setFileServerChannel
              data <- getEndpoint(s"channels.stats?profile=$profileId").flatMap(getBody200[api.ChannelStatsAll])
              _    <- addTestResult(assertTrue(
                        data.combined.totalPackageCount >= 5,
                        data.channels.length == 1,
                        data.channels(0).url.startsWith("http://localhost:"),
                      ))
            } yield ())
          },
        ),

        suite("plugins")(
          test("/plugins.added.list") {
            withTestResultRef(for {
              data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
              _    <- addTestResult(assertTrue(data == Seq.empty[String]))
            } yield ())
          },
          test("/plugins.add") {
            withTestResultRef(for {
              _    <- postEndpoint(s"plugins.add?profile=$profileId", jsonBody(Seq("memo:demo-package"))).flatMap(isOk200)
              _    <- postEndpoint(s"plugins.add?profile=$profileId", jsonBody(Seq("memo:demo-package"))).flatMap(isOk200)  // idempotent
              data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
              _    <- addTestResult(assertTrue(data == Seq("memo:demo-package")))
            } yield ())
          },
          test("/plugins.remove") {
            withTestResultRef(for {
              orig <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
              _    <- postEndpoint(s"plugins.add?profile=$profileId", jsonBody(Seq("test:nonexistent"))).flatMap(isOk200)
              data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
              _    <- addTestResult(assertTrue(data == orig ++ Seq("test:nonexistent")))
              _    <- postEndpoint(s"plugins.remove?profile=$profileId", jsonBody(Seq("test:nonexistent"))).flatMap(isOk200)
              data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
              _    <- addTestResult(assertTrue(data == orig))
              resp <- postEndpoint(s"plugins.remove?profile=$profileId", jsonBody(Seq("test:nonexistent")))
              _    <- addTestResult(assertTrue(resp.status.code == 400))
            } yield ())
          }
        ),

        suite("update")(
          test("/update (unauthorized)") {
            withTestResultRef(ZIO.scoped {
              for {
                url  <- endpoint(s"update?profile=$profileId").map(_.scheme(zio.http.Scheme.WS))
                ws   =  Handler.webSocket { channel => channel.receiveAll{ case _ => ZIO.unit }.zipRight(channel.shutdown) }
                _    <- ws.connect(url, zio.http.Headers.empty).flatMap(is401)  // no token
                _    <- ws.connect(url, zio.http.Headers(Header.Authorization.Bearer("incorrect-token"))).flatMap(is401)
                url  <- endpoint(s"update?profile=$profileId&token=incorrect-token").map(_.scheme(zio.http.Scheme.WS))
                _    <- ws.connect(url, zio.http.Headers.empty).flatMap(is401)
                token <- ZIO.serviceWithZIO[TestConfig](_.token.get.map(_.get))
                url  <- endpoint(s"update?profile=$profileId&token=${token.stringValue}").map(_.scheme(zio.http.Scheme.WS))  // passing token in query is possible for websocket endpoints
                resp <- ws.connect(url, zio.http.Headers.empty)
                _    <- assertTrue(resp.status.code == 101)
                tokenWeb <- ZIO.serviceWithZIO[TestConfig](_.tokenWeb.get.map(_.get.csrf.get))
                url  <- endpoint(s"update?profile=$profileId&token=${tokenWeb.stringValue}").map(_.scheme(zio.http.Scheme.WS))
                resp <- ws.connect(url, zio.http.Headers.empty)
                _    <- assertTrue(resp.status.code == 401)  // cookie missing
                cookie <- ZIO.serviceWithZIO[TestConfig](_.tokenWeb.get.map(_.get.accessToken))
                resp <- ws.connect(url, Headers(Header.Cookie(NonEmptyChunk(Cookie.Request(name = Constants.accessTokenCookieName(hostPrefix = true), content = cookie.stringValue)))))
                _    <- assertTrue(resp.status.code == 101)  // cookie+csrf present
              } yield ()
            })
          },
          test("/update (0 packages, abort update)") {
            withTestResultRef(ZIO.scoped {
              for {
                _ <- removeAll
                _ <- wsEndpoint(s"update?profile=$profileId",
                       respond = {
                         case msg: api.PromptMessage.InitialArgumentsForUpdate => ZIO.succeed(msg.responses("Default"))
                         case msg: api.PromptMessage.ConfirmUpdatePlan =>
                           for {
                             _  <- addTestResult(assertTrue(
                                     msg.toRemove.isEmpty,
                                     msg.toInstall.isEmpty,
                                     msg.choices == Seq("Yes", "No"),
                                   ))
                           } yield msg.responses("No")
                       },
                       checkMessages = expectMessages(_)(
                         "/prompt/json/update/initial-arguments",
                         "/prompt/confirmation/update/plan",
                         "/error/aborted",
                       ),
                     )
              } yield ()
            })
          },
          test("/update (0 packages, everything up-to-date)") {
            withTestResultRef(ZIO.scoped {
              for {
                _  <- removeAll
                _  <- wsEndpoint(s"update?profile=$profileId",
                        respond = {
                          case msg: api.PromptMessage.InitialArgumentsForUpdate => ZIO.succeed(msg.responses("Default"))
                          case msg: api.PromptMessage.ConfirmUpdatePlan =>
                            for {
                              _  <- addTestResult(assertTrue(
                                      msg.toRemove.isEmpty,
                                      msg.toInstall.isEmpty,
                                      msg.choices == Seq("Yes", "No"),
                                    ))
                            } yield msg.responses("Yes")
                        },
                        checkMessages = expectMessages(_)(
                          "/prompt/json/update/initial-arguments",
                          "/prompt/confirmation/update/plan",
                          jsonOk,
                        ),
                      )
              } yield ()
            })
          },
          test("/update (1 package with 2 dependencies, with variant, with download progress)") {
            withTestResultRef(ZIO.scoped {
              for {
                _ <- removeAll
                _ <- add("memo:demo-package")
                _ <- wsEndpoint(s"update?profile=$profileId",
                        respond = {
                        case msg: api.PromptMessage.InitialArgumentsForUpdate => ZIO.succeed(msg.responses("Default"))
                        case msg: api.PromptMessage.ChooseVariant =>
                          for {
                            _  <- addTestResult(assertTrue(
                                    msg.`package`.orgName == "memo:package-template-variants",
                                    msg.variantId == "driveside",
                                    msg.choices == Seq("right", "left"),
                                  ))
                          } yield msg.responses("right")
                        case msg: api.PromptMessage.ConfirmUpdatePlan =>
                          for {
                            _  <- addTestResult(assertTrue(
                                    msg.toRemove.isEmpty,
                                    msg.toInstall.length == 3,
                                    msg.choices == Seq("Yes", "No"),
                                  ))
                          } yield msg.responses("Yes")
                        case msg: api.PromptMessage.ConfirmInstallation =>
                          for {
                            _  <- addTestResult(assertTrue(
                                    msg.warnings.size == 1,
                                    msg.warnings("memo:package-template-basic").size == 2,
                                    msg.choices == Seq("Yes", "No"),
                                  ))
                          } yield msg.responses("Yes")
                        case msg: api.PromptMessage.ConfirmInstallingDlls => ZIO.succeed(msg.responses("Yes"))
                      },
                      checkMessages = queue => (for {
                        _    <- queue.take.flatMap(f => addTestResult(assertTrue(f.json("$type").str == "/prompt/json/update/initial-arguments")))
                        (msgs, f) <- takeUntil(queue)(!_.json("$type").str.startsWith("/progress/download/"))
                        sums =  msgs.map(_.json("$type").str).groupMapReduce(identity)(_ => 1)(_ + _)
                        _    <- addTestResult(assertTrue(sums == Map(
                                  "/progress/download/length" -> 3,
                                  "/progress/download/intermediate" -> 3,
                                  "/progress/download/finished" -> 3,
                                  "/progress/download/started" -> 3,
                                )))
                        _    <- addTestResult(assertTrue(f.json("$type").str == "/prompt/choice/update/variant"))
                        (msgs, f) <- takeUntil(queue)(!_.json("$type").str.startsWith("/progress/download/"))
                        sums =  msgs.map(_.json("$type").str).groupMapReduce(identity)(_ => 1)(_ + _)
                        _    <- addTestResult(assertTrue(
                                  sums("/progress/download/length") >= 1,
                                  sums("/progress/download/intermediate") >= 1,
                                  sums("/progress/download/finished") == 6,
                                  sums("/progress/download/started") == 6,
                                ))
                        _    <- addTestResult(assertTrue(f.json("$type").str == "/prompt/confirmation/update/plan"))
                        // from here on, two downloads in parallel
                        maxDownloads = 2
                        (msgs0, f) <- takeUntil(queue)(!_.json("$type").str.startsWith("/progress/download/"))
                        msgs = msgs0.map(_.json("$type").str)
                        _    <- ZIO.foldLeft(msgs)(0) { (numActive, progType) =>
                                  for {
                                    _ <- addTestResult(assertTrue(numActive >= 0, numActive <= maxDownloads))
                                  } yield progType match {
                                    case "/progress/download/started" => numActive + 1
                                    case "/progress/download/finished" => numActive - 1
                                    case _ => numActive
                                  }
                                }
                        sums =  msgs.groupMapReduce(identity)(_ => 1)(_ + _)
                        _    <- addTestResult(assertTrue(
                                  sums("/progress/download/length") >= 1,
                                  sums("/progress/download/intermediate") >= 1,
                                  sums("/progress/download/finished") == 6,
                                  sums("/progress/download/started") == 6,
                                ))
                        _    <- addTestResult(assertTrue(f.json("$type").str == "/progress/update/extraction"))
                        _    <- expectMessages(queue)(
                                  "/progress/update/extraction",
                                  "/progress/update/extraction",
                                  "/prompt/confirmation/update/warnings",
                                  "/prompt/confirmation/update/installing-dlls",
                                  jsonOk)
                      } yield ()),
                    )
              } yield ()
            })
          },
          test("/plugins.installed.list") {
            withTestResultRef(for {
              data <- getEndpoint(s"plugins.installed.list?profile=$profileId").flatMap(getBody200[Seq[ujson.Value]])
              _    <- addTestResult(assertTrue(
                        data.arr.length == 3,
                        data.arr.toSet == Set(
                          Obj("package" -> "memo:demo-package", "version" -> "1.0", "variant" -> Obj(), "explicit" -> true),
                          Obj("package" -> "memo:package-template-basic", "version" -> "2.0", "variant" -> Obj(), "explicit" -> false),
                          Obj("package" -> "memo:package-template-variants", "version" -> "1.0", "variant" -> Obj("driveside" -> "right"), "explicit" -> false),
                        ),
                      ))
            } yield ())
          },
          test("/variants.list") {
            withTestResultRef(for {
              data <- getEndpoint(s"variants.list?profile=$profileId").flatMap(getBody200[ujson.Value])
              _    <- addTestResult(assertTrue(data == Obj("variants" -> Obj("driveside" -> Obj("value" -> "right", "unused" -> false)))))
            } yield ())
          },
          test("/variants.reset") {
            withTestResultRef(for {
              _    <- postEndpoint(s"variants.reset?profile=$profileId", jsonBody(Seq("driveside"))).flatMap(isOk200)
              resp <- postEndpoint(s"variants.reset?profile=$profileId", jsonBody(Seq("driveside")))
              _    <- addTestResult(assertTrue(resp.status.code == 400))
              data <- getEndpoint(s"variants.list?profile=$profileId").flatMap(getBody200[ujson.Value])
              _    <- addTestResult(assertTrue(data == Obj("variants" -> Obj())))
            } yield ())
          },
          test("/update (switching variant)") {
            withTestResultRef(ZIO.scoped {
              for {
                pkgs   <- getEndpoint(s"plugins.installed.list?profile=$profileId").flatMap(getBody200[Seq[api.InstalledPkg]])
                _      <- addTestResult(assertTrue(pkgs.exists(pkg => pkg.variant.get("driveside").contains("right"))))
                _      <- wsEndpoint(s"update?profile=$profileId",
                            respond = {
                              case msg: api.PromptMessage.InitialArgumentsForUpdate => ZIO.succeed(msg.responses("Default"))
                              case msg: api.PromptMessage.ChooseVariant =>
                                for {
                                  _  <- addTestResult(assertTrue(
                                          msg.variantId == "driveside",
                                          msg.choices == Seq("right", "left"),
                                        ))
                                } yield msg.responses("left")
                              case msg: api.PromptMessage.ConfirmUpdatePlan =>
                                for {
                                  _  <- addTestResult(assertTrue(
                                          msg.toRemove.length == 1,
                                          msg.toInstall.length == 1,
                                          msg.toInstall(0).`package` == msg.toRemove(0).`package`,
                                          msg.toInstall(0).version == msg.toRemove(0).version,
                                          msg.toInstall(0).variant != msg.toRemove(0).variant,
                                          msg.choices == Seq("Yes", "No"),
                                        ))
                                } yield msg.responses("Yes")
                              case msg: api.PromptMessage.ConfirmInstallation =>
                                for {
                                  _  <- addTestResult(assertTrue(
                                          msg.warnings.size == 0,
                                          msg.choices == Seq("Yes", "No"),
                                        ))
                                } yield msg.responses("Yes")
                            },
                            filter = msg => !msg.json("$type").str.startsWith("/progress/download"),
                            checkMessages = expectMessages(_)(
                              "/prompt/json/update/initial-arguments",
                              "/prompt/choice/update/variant",
                              "/prompt/confirmation/update/plan",
                              "/progress/update/extraction",
                              "/prompt/confirmation/update/warnings",
                              jsonOk,
                            ),
                          )
              } yield ()
            })
          },
          test("/update (conditional variants)") {
            withTestResultRef(ZIO.scoped {
              for {
                _    <- ZIO.acquireRelease(add("test:conditional-variants"))(_ => remove("test:conditional-variants").orDie)
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = {
                            case msg: api.PromptMessage.InitialArgumentsForUpdate => ZIO.succeed(msg.responses("Default"))
                            case msg: api.PromptMessage.ChooseVariant =>
                              val testChoices = Map(
                                "nightmode" -> "standard",
                                "driveside" -> "left",
                                "style" -> "style1",
                                "capacity" -> "standard",
                                "CAM" -> "no",
                                "roadstyle" -> "US",
                              )
                              for {
                                _  <- addTestResult(assertTrue(
                                        testChoices.contains(msg.variantId),
                                      ))
                              } yield msg.responses(testChoices(msg.variantId))
                            case msg: api.PromptMessage.ConfirmUpdatePlan =>
                              for {
                                _ <- addTestResult(assertTrue(msg.toRemove.length == 0, msg.toInstall.length == 1))
                              } yield msg.responses("No")
                          },
                          filter = msg => !msg.json("$type").str.startsWith("/progress/"),
                          checkMessages = expectMessages(_)(
                            "/prompt/json/update/initial-arguments",
                            "/prompt/choice/update/variant",
                            "/prompt/choice/update/variant",
                            "/prompt/choice/update/variant",
                            "/prompt/choice/update/variant",
                            "/prompt/choice/update/variant",
                            "/prompt/confirmation/update/plan",
                            "/error/aborted",
                          ),
                        )
              } yield ()
            })
          },
          test("/update (unresolvable)") {
            withTestResultRef(ZIO.scoped {
              def respond(choice: String): PartialFunction[api.PromptMessage, RIO[Ref[TestResult], api.ResponseMessage]] = {
                case msg: api.PromptMessage.InitialArgumentsForUpdate => ZIO.succeed(msg.responses("Default"))
                case msg: api.PromptMessage.ConfirmRemoveUnresolvablePackages =>
                  for {
                    _ <- addTestResult(assertTrue(msg.packages.map(_.orgName) == Seq("test:nonexistent")))
                  } yield msg.responses(choice)
                case msg: api.PromptMessage.ConfirmUpdatePlan =>
                  for {
                    _ <- addTestResult(assertTrue(msg.toRemove.length == 0, msg.toInstall.length == 0))
                  } yield msg.responses("Yes")
              }
              for {
                _    <- add("test:nonexistent")
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = respond("No"),
                          filter = msg => !msg.json("$type").str.startsWith("/progress/download"),
                          checkMessages = expectMessages(_)(
                            "/prompt/json/update/initial-arguments",
                            "/prompt/confirmation/update/remove-unresolvable-packages",
                            "/error/unresolvable-dependencies",
                          ),
                        )
                data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
                _    <- addTestResult(assertTrue(data.contains("test:nonexistent")))
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = respond("Yes"),
                          filter = msg => !msg.json("$type").str.startsWith("/progress/download"),
                          checkMessages = expectMessages(_)(
                            "/prompt/json/update/initial-arguments",
                            "/prompt/confirmation/update/remove-unresolvable-packages",
                            "/prompt/confirmation/update/plan",
                            jsonOk,
                          ),
                        )
                data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
                _    <- addTestResult(assertTrue(!data.contains("test:nonexistent")))
              } yield ()
            })
          },
          test("/update (conflicting)") {
            withTestResultRef(ZIO.scoped {
              def respond(cancel: Boolean): PartialFunction[api.PromptMessage, RIO[Ref[TestResult], api.ResponseMessage]] = {
                case msg: api.PromptMessage.InitialArgumentsForUpdate => ZIO.succeed(msg.responses("Default"))
                case msg: api.PromptMessage.ChooseToRemoveConflictingPackages =>
                  val conflict = Seq(msg.conflict._1, msg.conflict._2).map(_.orgName)
                  val pkgs = Seq(msg.explicitPackages._1, msg.explicitPackages._2).map(_.map(_.orgName))
                  for {
                    _ <- addTestResult(assertTrue(conflict.toSet == Set("memo:conflicting-package", "memo:package-template-variants")))
                    _ <- addTestResult(assertTrue(pkgs.toSet == Set(Seq("memo:conflicting-package"), Seq("memo:demo-package"))))
                  } yield msg.responses(if (cancel) "Cancel" else msg.choices(conflict.indexOf("memo:conflicting-package")))
                case msg: api.PromptMessage.ConfirmUpdatePlan =>
                  for {
                    _ <- addTestResult(assertTrue(msg.toRemove.length == 0, msg.toInstall.length == 0))
                  } yield msg.responses("Yes")
              }
              for {
                _    <- add("memo:conflicting-package")
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = respond(cancel = true),
                          filter = msg => !msg.json("$type").str.startsWith("/progress/download"),
                          checkMessages = expectMessages(_)(
                            "/prompt/json/update/initial-arguments",
                            "/prompt/choice/update/remove-conflicting-packages",
                            "/error/conflicting-packages",
                          ),
                        )
                data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
                _    <- addTestResult(assertTrue(data.contains("memo:conflicting-package")))
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = respond(cancel = false),
                          filter = msg => !msg.json("$type").str.startsWith("/progress/download"),
                          checkMessages = expectMessages(_)(
                            "/prompt/json/update/initial-arguments",
                            "/prompt/choice/update/remove-conflicting-packages",
                            "/prompt/confirmation/update/plan",
                            jsonOk,
                          ),
                        )
                data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
                _    <- addTestResult(assertTrue(!data.contains("memo:conflicting-package")))
              } yield ()
            })
          },
          test("/update (reinstall)") {
            withTestResultRef(ZIO.scoped {
              def respond(upToDate: Boolean): PartialFunction[api.PromptMessage, RIO[Ref[TestResult], api.ResponseMessage]] = {
                case msg: api.PromptMessage.ConfirmUpdatePlan =>
                  for {
                    _  <- addTestResult(
                            if (upToDate) assertTrue(msg.toRemove.isEmpty, msg.toInstall.isEmpty)
                            else assertTrue(
                              msg.toRemove == msg.toInstall,
                              msg.toRemove.length == 1,
                              msg.toRemove.head.`package`.orgName == "memo:demo-package",
                            )
                          )
                  } yield msg.responses("Yes")
                case msg: (api.PromptMessage.InitialArgumentsForUpdate
                        | api.PromptMessage.ConfirmInstallation
                        | api.PromptMessage.ConfirmInstallingDlls) => respondYes(msg)
              }
              def doUpdate(upToDate: Boolean, expectRedownload: Boolean = false) =
                wsEndpoint(s"update?profile=$profileId",
                  respond = respond(upToDate = upToDate),
                  filter = msg => { val s = msg.json("$type").str; s.startsWith("/result") || s == "/progress/download/started" },
                  checkMessages = queue => (for {
                    (msgs, f)  <- takeUntil(queue)(!_.json("$type").str.startsWith("/progress/download"))
                    sums       =  msgs.map(_.json("$type").str).groupMapReduce(identity)(_ => 1)(_ + _)
                    _          <- addTestResult(assertTrue(if (!expectRedownload) sums.isEmpty else (sums == Map("/progress/download/started" -> 3))))
                    _          <- addTestResult(assertTrue(f.json == jsonOk))
                  } yield ()),
                )
              for {
                _  <- doUpdate(upToDate = true)
                _  <- postEndpoint(s"plugins.reinstall?profile=$profileId", jsonBody(Seq("memo:demo-package"))).flatMap(isOk200)
                _  <- doUpdate(upToDate = false, expectRedownload = false)
                _  <- doUpdate(upToDate = true)
                _  <- postEndpoint(s"plugins.reinstall?profile=$profileId&redownload", jsonBody(Seq("memo:demo-package"))).flatMap(isOk200)
                _  <- doUpdate(upToDate = false, expectRedownload = true)
                _  <- doUpdate(upToDate = true)
              } yield ()
            })
          },
          test("/update (invalid asset checksum)") {
            withTestResultRef(ZIO.scoped {
              for {
                _    <- ZIO.acquireRelease(add("test:wrong-asset-checksum"))(_ => remove("test:wrong-asset-checksum").orDie)
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = respondYes,
                          filter = msg => !msg.json("$type").str.startsWith("/progress"),
                          checkMessages = expectMessages(_)(
                            "/prompt/json/update/initial-arguments",
                            "/prompt/confirmation/update/plan",
                            "/error/download-failed",
                          ),
                        )
              } yield ()
            })
          },
          test("/update (dll invalid checksum)") {
            withTestResultRef(ZIO.scoped {
              for {
                _    <- ZIO.acquireRelease(add("test:dll-wrong-checksum"))(_ => remove("test:dll-wrong-checksum").orDie)
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = respondYes,
                          filter = msg => !msg.json("$type").str.startsWith("/progress"),
                          checkMessages = expectMessages(_)(
                            "/prompt/json/update/initial-arguments",
                            "/prompt/confirmation/update/plan",
                            "/error/extraction-failed",
                          ),
                        )
              } yield ()
            })
          },
          suite("/update (dll)") {
            Chunk(true, false).map { disallowSymLinking0 =>  // tests both *symlinking* DLLs and *moving* DLLs (fallback on Windows)
              test(if (disallowSymLinking0) "no symlink (for Windows)" else "symlink") {
                withTestResultRef(ZIO.scoped {
                  for {
                    _    <- ZIO.whenDiscard(disallowSymLinking0)(ZIO.acquireRelease(ZIO.succeed { disallowSymLinking = true })(_ => ZIO.succeed { disallowSymLinking = false }))
                    _    <- ZIO.acquireRelease(add("test:dll"))(_ => (remove("test:dll") *> update).orDie)
                    _    <- wsEndpoint(s"update?profile=$profileId",
                              respond = {
                                case msg: api.PromptMessage.ConfirmInstallingDlls =>
                                  for {
                                    _  <- addTestResult(assertTrue(
                                            msg.dllsInstalled.size == 1,
                                            msg.dllsInstalled.head.url.toString == "http://localhost:8090/files/magic.dll",
                                            msg.dllsInstalled.head.assetMetadataUrl.toString == "http://localhost:8090/metadata/sc4pacAsset/test-magic-dll/1/pkg.json",
                                            msg.dllsInstalled.head.packageMetadataUrl.toString == "http://localhost:8090/metadata/test/dll/1/pkg.json",
                                            msg.choices == Seq("Yes", "No"),
                                          ))
                                  } yield msg.responses("Yes")
                                case msg => respondYes(msg)
                              },
                              filter = msg => !msg.json("$type").str.startsWith("/progress"),
                              checkMessages = expectMessages(_)(
                                "/prompt/json/update/initial-arguments",
                                "/prompt/confirmation/update/plan",
                                "/prompt/confirmation/update/warnings",
                                "/prompt/confirmation/update/installing-dlls",
                                jsonOk,
                              ),
                            )
                    pluginsRoot  <- ZIO.serviceWith[ProfilesDir](_.path / s"$profileId" / "plugins")
                    dll          =  pluginsRoot / "magic.dll"
                    isLink       <- ZIO.attemptBlockingIO(os.isLink(dll))
                    _            <- addTestResult(assertTrue(isLink != disallowSymLinking0))
                  } yield ()
                })
              }
            }
          },
          test("/update (ini)") {
            withTestResultRef(ZIO.scoped {
              for {
                _            <- ZIO.acquireRelease(add("test:ini"))(_ => (remove("test:ini") *> update).orDie)
                _            <- wsEndpoint(s"update?profile=$profileId",
                                  respond = {
                                    case msg: api.PromptMessage.ConfirmIniManualEdit =>
                                      addTestResult(assertTrue(
                                        msg.iniFiles.exists(item =>
                                          item.tmpIni.toString == "magic_sc4pacnew.ini" &&
                                          item.finalName == "magic.ini" &&
                                          item.`package`.orgName == "test:ini"
                                        ),
                                        msg.iniFiles.length == 1,
                                      )) *>
                                      ZIO.succeed(msg.responses("Yes"))
                                    case msg => respondYes(msg)
                                  },
                                  filter = msg => !msg.json("$type").str.startsWith("/progress"),
                                  checkMessages = expectMessages(_)(
                                    "/prompt/json/update/initial-arguments",
                                    "/prompt/confirmation/update/plan",
                                    "/prompt/confirmation/update/warnings",
                                    "/prompt/confirmation/update/ini-manual-edit",
                                    jsonOk,
                                  ),
                                )
                pluginsRoot  <- ZIO.serviceWith[ProfilesDir](_.path / s"$profileId" / "plugins")
                iniTmpPath   =  pluginsRoot / "magic_sc4pacnew.ini"
                exists       <- ZIO.attemptBlockingIO(os.exists(iniTmpPath))
                _            <- addTestResult(assertTrue(exists))
              } yield ()
            })
          },
          test("/update (ini reinstall, manual-edit prompt only if final ini missing)") {
            withTestResultRef(ZIO.scoped {
              def doUpdateExpectIniMessages(msg: (String | ujson.Value)*) =
                wsEndpoint(s"update?profile=$profileId",
                  respond = respondYes,
                  filter = msg => { val t = msg.json("$type").str; t.contains("/ini-manual-edit") || t.startsWith("/result") || t.contains("/error") },
                  checkMessages = expectMessages(_)(msg*),
                )
              for {
                pluginsRoot  <- ZIO.serviceWith[ProfilesDir](_.path / s"$profileId" / "plugins")
                iniFinalPath = pluginsRoot / "magic.ini"
                iniTmpPath   = pluginsRoot / "magic_sc4pacnew.ini"
                _    <- add("test:ini") *> doUpdateExpectIniMessages("/prompt/confirmation/update/ini-manual-edit", jsonOk)
                // Rename the ini file to its final location
                // Reinstall: should NOT see prompt if final ini exists
                _    <- ZIO.attemptBlockingIO(os.copy.over(iniTmpPath, iniFinalPath, replaceExisting = true))
                _    <- reinstall("test:ini") *> doUpdateExpectIniMessages(/*no ini prompt*/ jsonOk)
                _    <- ZIO.attemptBlockingIO(os.remove(iniTmpPath, checkExists = false))
                _    <- reinstall("test:ini") *> doUpdateExpectIniMessages(/*no ini prompt*/ jsonOk)
                _    <- ZIO.attemptBlockingIO(os.exists(iniTmpPath)).flatMap(exists => addTestResult(assertTrue(!exists)))
                // Remove the final ini, reinstall: should see prompt again
                _    <- ZIO.attemptBlockingIO(os.remove(iniFinalPath, checkExists = false))
                _    <- reinstall("test:ini") *> doUpdateExpectIniMessages("/prompt/confirmation/update/ini-manual-edit", jsonOk)
              } yield ()
            })
          },
          test("/update (lua)") {
            withTestResultRef(ZIO.scoped {
              for {
                _    <- add("test:lua")
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = {
                            case msg: api.PromptMessage.ConfirmInstallingScripts =>
                              for {
                                _  <- addTestResult(assertTrue(
                                        msg.scriptsInstalled.size == 1,
                                        msg.scriptsInstalled.head.url.toString == "http://localhost:8090/files/lua.dat",
                                        msg.scriptsInstalled.head.file.toString == "150-mods/test.lua.1.sc4pac/lua.dat",
                                        msg.scriptsInstalled.head.`package`.orgName == "test:lua",
                                        msg.scriptsInstalled.head.tgis == Seq("T:0xCA63E2A3, G:0x4A5E8EF6, I:0x00000001"),
                                        msg.luaSandboxInstalled == false,
                                        msg.choices == Seq("Yes", "No"),
                                      ))
                              } yield msg.responses("Yes")
                            case msg => respondYes(msg)
                          },
                          filter = msg => !msg.json("$type").str.startsWith("/progress"),
                          checkMessages = expectMessages(_)(
                            "/prompt/json/update/initial-arguments",
                            "/prompt/confirmation/update/plan",
                            "/prompt/confirmation/update/warnings",
                            "/prompt/confirmation/update/installing-scripts",
                            jsonOk,
                          ),
                        )
              } yield ()
            })
          },
          test("/update (uninstall all)") {
            withTestResultRef(ZIO.scoped {
              for {
                _    <- removeAll
                _    <- wsEndpoint(s"update?profile=$profileId",
                          respond = respondYes,
                          filter = msg => msg.json("$type").str.startsWith("/result"),
                          checkMessages = expectMessages(_)(jsonOk),
                        )
                data <- getEndpoint(s"plugins.added.list?profile=$profileId").flatMap(getBody200[Seq[String]])
                _    <- addTestResult(assertTrue(data == Nil))
                data <- getEndpoint(s"variants.list?profile=$profileId").flatMap(getBody200[ujson.Value])
                _    <- addTestResult(assertTrue(data("variants")("driveside")("unused").bool == true))
                _    <- addTestResult(assertTrue(data("variants").obj.forall(_._2("unused").bool) == true))
              } yield ()
            })
          },
          test("/update (error injected)") {
            withTestResultRef(ZIO.scoped {
              for {
                _  <- ZIO.acquireRelease(ZIO.succeed { injectError = ZIO.fail(new Exception("injected error")) })(_ => ZIO.succeed { injectError = ZIO.unit })
                _  <- wsEndpoint(s"update?profile=$profileId",
                        respond = { case _ => throw new AssertionError },
                        filter = msg => !msg.json("$type").str.startsWith("/progress/"),
                        checkMessages = queue => (for {
                          _  <- queue.take.flatMap(f => addTestResult(assertTrue(
                                  f.json("$type").str == "/error/server-error",
                                  f.json("title").str.startsWith("Unexpected error during Update."),
                                  f.json("detail").str.contains("injected error"),
                          )))
                        } yield ()),
                      )
              } yield ()
            })
          },
          test("/update (defect injected)") {
            withTestResultRef(
              ZIO.foreachDiscard(Seq(
                ZIO.die(new Exception("injected defect")),
                ZIO.die(new OutOfMemoryError("injected defect")),
              )) { injectErr0 =>
                ZIO.scoped {
                  for {
                    _  <- ZIO.acquireRelease(ZIO.succeed { injectError = injectErr0 })(_ => ZIO.succeed { injectError = ZIO.unit })
                    _  <- wsEndpoint(s"update?profile=$profileId",
                            respond = { case _ => throw new AssertionError },
                            filter = msg => !msg.json("$type").str.startsWith("/progress/"),
                            checkMessages = queue => (for {
                              _  <- queue.take.flatMap(f => addTestResult(assertTrue(
                                      f.json("$type").str == "/error/server-error",
                                      f.json("title").str.startsWith("Unexpected error during Update (defect)."),
                                      f.json("detail").str.contains("injected defect"),
                              )))
                            } yield ()),
                          )
                  } yield ()
                }
              }
            )
          },
        ),

        test("/plugins.repair.scan + /plugins.repair") {
          withTestResultRef(for {
            pluginsRoot  <- ZIO.serviceWith[ProfilesDir](_.path / s"$profileId" / "plugins")
            _            <- addTestResult(assertTrue(os.exists(pluginsRoot)))
            subdir       =  pluginsRoot / "010-test" / "outdated-folder.sc4pac"
            _            <- ZIO.attemptBlockingIO(os.makeDir.all(subdir))
            promptMsg    <- getEndpoint(s"plugins.repair.scan?profile=$profileId").flatMap(getBody200[api.PromptMessage.ConfirmRepairPlan])
            exists       <- ZIO.attemptBlockingIO(os.exists(subdir))
            _            <- addTestResult(assertTrue(
                              promptMsg.plan.incompletePackages.isEmpty,
                              promptMsg.plan.orphanFiles == Seq(subdir.subRelativeTo(pluginsRoot)),
                              promptMsg.choices == Seq("Yes"),
                              exists,
                            ))
            _            <- postEndpoint(s"plugins.repair?profile=$profileId", jsonBody(promptMsg.responses("Yes"))).flatMap(isOk200)
            exists       <- ZIO.attemptBlockingIO(os.exists(subdir))
            _            <- addTestResult(assertTrue(!exists))
            resp         <- postEndpoint(s"plugins.repair?profile=$profileId", jsonBody(promptMsg.responses("Yes")))
            _            <- addTestResult(assertTrue(resp.status.code == 404))  // replay not allowed
          } yield ())
        },
        suite("/plugins.repair.scan (pkgHash)") {
          val damageOps = Chunk(
            "damaged file" -> ((pkgFolder: os.Path) => ZIO.attemptBlockingIO(os.write.append(pkgFolder / "magic.dll", "more bytes"))),
            "extra file"   -> ((pkgFolder: os.Path) => ZIO.attemptBlockingIO(os.write(pkgFolder / "unknown.sav", "DBPF-dummy-sav-file-contents"))),
            "removed file" -> ((pkgFolder: os.Path) => ZIO.attemptBlockingIO(os.remove(pkgFolder / "magic.dll"))),
          )
          damageOps.map { (testName, damageOp) =>
            test(testName) {
              withTestResultRef(ZIO.scoped {
                for {
                  _            <- ZIO.acquireRelease(add("test:dll") *> update)(_ => (remove("test:dll") *> update).orDie)
                  promptMsg    <- getEndpoint(s"plugins.repair.scan?profile=$profileId").flatMap(getBody200[api.PromptMessage.ConfirmRepairPlan])
                  pluginsRoot  <- ZIO.serviceWith[ProfilesDir](_.path / s"$profileId" / "plugins")
                  pkgFolder    =  pluginsRoot / "150-mods" / "test.dll.1.sc4pac"
                  magicDll     =  pkgFolder / "magic.dll"
                  exists       <- ZIO.attemptBlockingIO(os.exists(magicDll))
                  _            <- addTestResult(assertTrue(
                                    promptMsg.plan.isUpToDate,
                                    exists,
                                  ))
                  _            <- damageOp(pkgFolder)
                  promptMsg    <- getEndpoint(s"plugins.repair.scan?profile=$profileId").flatMap(getBody200[api.PromptMessage.ConfirmRepairPlan])
                  _            <- addTestResult(assertTrue(
                                    promptMsg.plan.incompletePackages.map(_.orgName) == Seq("test:dll"),
                                  ))
                  _            <- postEndpoint(s"plugins.repair?profile=$profileId", jsonBody(promptMsg.responses("Yes")))
                  _            <- update
                  promptMsg    <- getEndpoint(s"plugins.repair.scan?profile=$profileId").flatMap(getBody200[api.PromptMessage.ConfirmRepairPlan])
                  _            <- addTestResult(assertTrue(promptMsg.plan.isUpToDate))
                } yield ()
              })
            }
          }
        },

      )
    }).provideSomeLayerShared(fileServerLayer)  // shared across all tests
      .provideSomeLayer(currentProfileLayer),

  ).provideShared(  // shared across all tests
    profilesDirLayer,
    testFileSystemLayer,
    Integrity.live,
    serverLayer,
    api.ProfileRepo.live,
    api.MultiProfileStorage.live,
    tokenServiceLayer,
    testConfigLayer,
    Client.default,
  ) @@ TestAspect.sequential @@ TestAspect.withLiveClock @@ TestAspect.timeout(30.seconds)

}
