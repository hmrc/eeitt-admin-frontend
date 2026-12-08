/*
 * Copyright 2023 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.eeittadminfrontend.connectors

import cats.data.EitherT
import cats.effect.{ Blocker, ContextShift, IO }
import github4s.{ GHError, Github }
import github4s.Decoders._
import github4s.domain.{ Commit, Content, Pagination, RefCommit }

import java.io.IOException
import java.nio.charset.StandardCharsets.US_ASCII
import java.security.MessageDigest
import java.util.concurrent.Executors
import javax.inject.Inject
import org.apache.commons.codec.binary.Hex
import org.http4s.{ EntityDecoder, Header, Request, Uri }
import org.http4s.circe.CirceEntityDecoder._
import org.http4s.client.{ Client, JavaNetClientBuilder, UnexpectedStatus }
import org.slf4j.{ Logger, LoggerFactory }
import uk.gov.hmrc.eeittadminfrontend.deployment.GithubPath.asPath

import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import uk.gov.hmrc.eeittadminfrontend.deployment.{ BlobSha, CommitSha, GithubPath }
import uk.gov.hmrc.eeittadminfrontend.models.github.{ Authorization, BranchHead }
import uk.gov.hmrc.eeittadminfrontend.proxy.ProxyProvider

class GithubConnector @Inject() (authorization: Authorization, proxyProvider: ProxyProvider)(implicit
  ec: ExecutionContext
) {

  private val logger: Logger = LoggerFactory.getLogger(getClass)

  val repoOwner = authorization.repoOwner
  val repoName = authorization.repoName
  private val main = Some("main")
  val githubExtensions = List(".json", ".hbs")

  implicit val cs: ContextShift[IO] = IO.contextShift(ec)
  val httpClient: Client[IO] = {
    val blockingPool = Executors.newFixedThreadPool(5)
    val blocker = Blocker.liftExecutorService(blockingPool)
    val cb = JavaNetClientBuilder[IO](blocker)

    proxyProvider.maybeProxy.fold(cb)(cb.withProxy).create // use BlazeClientBuilder for production use
  }

  val gh = Github[IO](httpClient, Some(authorization.accessToken))

  def lastCommit: IO[Either[String, Commit]] =
    branchHead(None).map(_.flatMap {
      case BranchHead.Current(commit, _) => Right(commit)
      case BranchHead.NotModified        => logError("GitHub returned an unexpected 304 for the deployment branch")
    })

  def branchHead(etag: Option[String]): IO[Either[String, BranchHead]] =
    gh.repos
      .listCommits(
        repoOwner,
        repoName,
        sha = main,
        pagination = Some(Pagination(1, 1)),
        headers = etag.map("If-None-Match" -> _).toMap
      )
      .map { response =>
        if (response.statusCode == 304 && etag.isDefined) Right(BranchHead.NotModified)
        else
          response.result match {
            case Right(commit :: _) =>
              val nextEtag = response.headers.collectFirst {
                case (name, value) if name.equalsIgnoreCase("ETag") =>
                  value
              }
              Right(BranchHead.Current(commit, nextEtag))
            case Right(Nil) => logError("No commit found for the GitHub deployment branch")
            case Left(e)    => logError(s"Error when fetching last commit: ${e.getMessage}", e)
          }
      }

  def getCommit(commitSha: CommitSha): IO[Either[String, RefCommit]] =
    gh.gitData.getCommit(repoOwner, repoName, commitSha.value).map { response =>
      response.result match {
        case Right(r) => Right(r)
        case Left(e) =>
          logError(s"Error when fetching commit ${commitSha.value}: ${e.getMessage}", e)
      }
    }

  def getCommitByPath(githubPath: GithubPath, commit: CommitSha): IO[Either[String, Commit]] = {
    // We can't use gh.repos.listCommits() since it is not handling '&' character in filename correctly.
    val uri = Uri(
      scheme = Some(Uri.Scheme.https),
      authority = Some(Uri.Authority(host = Uri.RegName("api.github.com"))),
      path = s"repos/$repoOwner/$repoName/commits"
    ).withQueryParam("path", asPath(githubPath))
      .withQueryParam("sha", commit.value)
      .withQueryParam("per_page", 1)

    httpClient
      .expect[List[Commit]](
        Request[IO]()
          .withUri(uri)
          .withHeaders(List(Header("Authorization", s"Bearer ${authorization.accessToken}")): _*)
      )
      .attempt
      .map {
        case Right(commit :: _) => Right(commit)
        case Right(Nil)         => logError(s"No commit found for $githubPath")
        case Left(e) =>
          logError(s"Failed to query commits $uri because ${e.getMessage} ", e)
      }
  }

  def listTemplates(commit: CommitSha): IO[Either[String, List[Content]]] = {
    import cats.syntax.all._

    val subdirectories =
      List(GithubPath.HandlebarsPath, GithubPath.HandlebarsSchemaPath).map(asPath(_).stripSuffix("/"))
    def list(directory: String): EitherT[IO, String, List[Content]] =
      EitherT(gh.repos.getContents(repoOwner, repoName, directory, Some(commit.value)).map { response =>
        response.result match {
          case Right(entries) if entries.size < 1000 => Right(entries.toList)
          case Right(_)                              => logError(s"Cannot verify a complete GitHub listing for $directory at ${commit.value}")
          case Left(e)                               => logError(s"Templates search failed for $directory at ${commit.value}: ${e.getMessage}", e)
        }
      })

    (for {
      root <- list(".")
      presentDirectories =
        subdirectories.filter(dir => root.exists(entry => entry.`type` == "dir" && entry.name == dir))
      subdirectoryEntries <- presentDirectories.traverse(list)
      templates = (root ++ subdirectoryEntries.flatten)
                    .filter(entry => entry.`type` == "file" && githubExtensions.exists(entry.name.endsWith))
      _ <- EitherT.cond[IO](templates.nonEmpty, (), s"No template files found at ${commit.value}")
    } yield templates).value
  }

  def getBlob(sha: BlobSha): IO[Either[String, Array[Byte]]] = {
    val uri = Uri(
      scheme = Some(Uri.Scheme.https),
      authority = Some(Uri.Authority(host = Uri.RegName("api.github.com"))),
      path = s"repos/$repoOwner/$repoName/git/blobs/${sha.value}"
    )
    val request = Request[IO](uri = uri).putHeaders(
      Header("Authorization", s"Bearer ${authorization.accessToken}"),
      Header("Accept", "application/vnd.github.raw+json")
    )

    def requestBlob(retry: Boolean): IO[Either[String, Array[Byte]]] = {
      def failed(reason: String, retryable: Boolean): IO[Either[String, Array[Byte]]] = {
        val error = s"Cannot download blob ${sha.value}: $reason"
        if (retry && retryable)
          IO(logger.warn(s"$error; retrying once")) *> IO.timer(ec).sleep(250.millis) *> IO.defer(requestBlob(false))
        else IO(logError(error))
      }

      val response = httpClient.run(request).use { response =>
        if (response.status.isSuccess)
          response.as[Array[Byte]](IO.ioConcurrentEffect(cs), EntityDecoder.byteArrayDecoder[IO]).map { bytes =>
            if (gitBlobSha(bytes) == sha.value) Right(bytes)
            else {
              val metadata = response.headers.toList
                .collect {
                  case header
                      if Set("content-type", "content-encoding", "x-github-media-type")
                        .exists(header.name.value.equalsIgnoreCase) =>
                    s"${header.name.value}: ${header.value}"
                }
                .mkString(", ")
              Left(s"response bytes did not match the requested Git blob hash (${bytes.length} bytes; $metadata)")
            }
          }
        else IO.raiseError[Either[String, Array[Byte]]](UnexpectedStatus(response.status))
      }
      response.attempt.flatMap {
        case Right(success @ Right(_)) => IO.pure(success)
        case Right(Left(reason))       => failed(reason, retryable = true)
        case Left(error: UnexpectedStatus) =>
          failed(error.getMessage, Set(500, 502, 503, 504).contains(error.status.code))
        case Left(error: IOException) => failed(error.getMessage, retryable = true)
        case Left(error)              => IO.raiseError(error)
      }
    }

    requestBlob(retry = true)
  }

  private def gitBlobSha(bytes: Array[Byte]): String = {
    val digest = MessageDigest.getInstance("SHA-1")
    digest.update(s"blob ${bytes.length}".getBytes(US_ASCII))
    digest.update(0.toByte)
    Hex.encodeHexString(digest.digest(bytes))
  }

  private def logError[A](errorMessage: String, e: Throwable): Either[String, A] = {
    logger.error(errorMessage, e)
    logError(errorMessage)
  }
  private def logError[A](errorMessage: String, e: GHError): Either[String, A] = {
    logger.error(errorMessage, e)
    logError(errorMessage)
  }
  private def logError[A](errorMessage: String): Either[String, A] = {
    logger.error(errorMessage)
    Left(errorMessage)
  }
}
