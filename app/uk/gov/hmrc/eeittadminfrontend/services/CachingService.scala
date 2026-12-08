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

package uk.gov.hmrc.eeittadminfrontend.services

import cats.data.EitherT
import cats.effect.{ ContextShift, IO }
import cats.effect.concurrent.Semaphore
import cats.syntax.all._
import github4s.domain.{ Commit, Content }
import java.util.concurrent.atomic.{ AtomicInteger }
import javax.inject.Inject
import org.mongodb.scala.bson.ObjectId
import org.slf4j.{ Logger, LoggerFactory }
import uk.gov.hmrc.eeittadminfrontend.deployment.{ BlobSha, CommitSha, Filename, GithubContent, GithubPath }
import uk.gov.hmrc.eeittadminfrontend.models.github.{ BranchHead, TemplateSnapshot }
import uk.gov.hmrc.eeittadminfrontend.repo.TemplateSnapshotRepo

import scala.concurrent.{ ExecutionContext, Future }
import scala.util.{ Failure, Success }
import scala.util.control.NonFatal

sealed trait CacheStatus

object CacheStatus {
  case object Uninitialized extends CacheStatus
  case object Unavailable extends CacheStatus
  case class Failed(previous: Option[Refreshed]) extends CacheStatus
  case class ResetFailed(previous: Option[Refreshed]) extends CacheStatus
  case class Refreshed(commit: Commit) extends CacheStatus
  case class RefreshInProgress(progress: Int, total: Option[Int]) extends CacheStatus
}

object CachingService {
  sealed trait ResetResult
  object ResetResult {
    case object Cleared extends ResetResult
    case object Failed extends ResetResult
    case object Busy extends ResetResult
  }

  private case class Progress(completed: AtomicInteger, total: Option[Int])
  private case class State(
    progress: Option[Progress],
    failed: Boolean,
    resetFailed: Boolean = false,
    refreshRevision: Option[Option[ObjectId]] = None
  )
}

class CachingService @Inject() (githubService: GithubService, repo: TemplateSnapshotRepo)(implicit
  ec: ExecutionContext
) {
  import CachingService._

  private val logger: Logger = LoggerFactory.getLogger(getClass)
  private implicit val contextShift: ContextShift[IO] = IO.contextShift(ec)
  private val maxConcurrentBlobDownloads = 5L
  @volatile private var state = State(None, failed = false)

  def readySnapshot: Future[Option[TemplateSnapshot]] =
    if (state.progress.isDefined) Future.successful(None)
    else repo.pointer.flatMap(pointer => load(pointer.flatMap(_.current)))

  def reviewedContent(filename: Filename, commit: CommitSha, blob: BlobSha): Future[Either[String, GithubContent]] =
    repo.pointer
      .flatMap { pointer =>
        val id = pointer.flatMap(_.current)
        load(id).flatMap {
          case Some(snapshot) =>
            repo.pointer.map(current => Option.when(current.flatMap(_.current) == id)(snapshot))
          case None => Future.successful(None)
        }
      }
      .transform {
        case Success(snapshot) =>
          snapshot.flatMap(_.deploymentConflict) match {
            case Some(error) =>
              logger.warn(s"Deployment blocked: $error")
              Success(Left(error))
            case None =>
              val content = snapshot
                .filter(_.commit.sha == commit.value)
                .flatMap(_.contents.get(filename))
                .filter(_.blobSha == blob)
              if (content.isEmpty)
                logger.warn(
                  s"Deployment blocked: ${filename.value} no longer matches reviewed commit ${commit.value} and blob ${blob.value}"
                )
              Success(
                content.toRight("The template cache has changed. Refresh the cache and review this template again.")
              )
          }
        case Failure(error) =>
          logger.error(s"Deployment blocked: could not verify the shared template cache for ${filename.value}", error)
          Success(Left("Could not verify the template cache. Refresh the cache and review this template again."))
      }

  def cacheStatus: Future[CacheStatus] =
    state.progress match {
      case Some(progress) => Future.successful(CacheStatus.RefreshInProgress(progress.completed.get(), progress.total))
      case None =>
        repo.pointer
          .map { pointer =>
            val saved = pointer.flatMap(_.metadata).map(metadata => CacheStatus.Refreshed(metadata.commit))
            state match {
              case State(Some(progress), _, _, _) =>
                CacheStatus.RefreshInProgress(progress.completed.get(), progress.total)
              case State(None, _, true, _) => CacheStatus.ResetFailed(saved)
              case State(None, true, _, revision) if revision.forall(_ == pointer.map(_.revision)) =>
                CacheStatus.Failed(saved)
              case _ => saved.getOrElse(CacheStatus.Uninitialized)
            }
          }
          .recover { case NonFatal(error) =>
            logger.error("Could not read the shared GitHub template cache status", error)
            CacheStatus.Unavailable
          }
    }

  private def retrieveTemplates(
    reusable: Option[TemplateSnapshot],
    branch: BranchHead.Current,
    entries: List[Content]
  ): EitherT[IO, String, TemplateSnapshot] = {
    val commitSha = CommitSha(branch.commit.sha)
    val progress = Progress(new AtomicInteger(0), Some(entries.size))
    if (entries.map(_.name).distinct.size != entries.size)
      EitherT.leftT("GitHub templates contain duplicate filenames; deployment requires unique filenames")
    else
      EitherT
        .liftF(IO { state = state.copy(progress = Some(progress)) } *> Semaphore[IO](maxConcurrentBlobDownloads))
        .flatMap { downloads =>
          entries
            .groupBy(entry => GithubPath(entry.path))
            .toList
            .parTraverse { case (path, files) =>
              val contents = files.parTraverse { file =>
                val filename = Filename(file.name)
                val sha = BlobSha(file.sha)
                val cached =
                  reusable.flatMap(_.contents.get(filename)).filter(entry => entry.blobSha == sha && entry.path == path)
                val content = cached.fold(
                  EitherT(downloads.withPermit(githubService.retrieveFormTemplate(filename, sha, path).value))
                ) { entry =>
                  EitherT.rightT[IO, String]((entry.formTemplateId, entry.content))
                }
                content.map { case (formTemplateId, value) =>
                  val _ = progress.completed.incrementAndGet()
                  (filename, sha, formTemplateId, value)
                }
              }
              (githubService.getCommitByPath(path, commitSha), contents).parMapN { case (commit, files) =>
                files.map { case (filename, sha, formTemplateId, value) =>
                  filename -> GithubContent(formTemplateId, value, sha, CommitSha(commit.sha), path)
                }
              }
            }
            .map(results => TemplateSnapshot(branch.commit, branch.etag, results.flatten.toMap))
        }
  }

  private def begin(): Boolean = synchronized {
    if (state.progress.isDefined) false
    else {
      state = State(Some(Progress(new AtomicInteger(0), None)), failed = false)
      true
    }
  }

  def refreshCache(): Unit =
    if (begin()) {
      val refresh = for {
        pointer <- EitherT.liftF[IO, String, Option[TemplateSnapshotRepo.Pointer]](
                     IO.fromFuture(IO(repo.pointer))
                       .flatTap(p =>
                         IO {
                           state = state.copy(refreshRevision = Some(p.map(_.revision)))
                         }
                       )
                   )
        metadata = pointer.flatMap(_.metadata)
        head <- githubService.branchHead(metadata.flatMap(_.etag))
        ready <- head match {
                   case BranchHead.NotModified =>
                     EitherT.fromOption[IO](metadata, "GitHub returned 304 without a cached snapshot")
                   case BranchHead.Current(commit, _) if metadata.exists(_.commit.sha == commit.sha) =>
                     EitherT.fromOption[IO](metadata, "Missing cached GitHub snapshot")
                   case branch @ BranchHead.Current(commit, _) =>
                     for {
                       previous <- EitherT.liftF[IO, String, Option[TemplateSnapshot]](
                                     IO.fromFuture(IO(load(pointer.flatMap(_.current))))
                                   )
                       entries  <- githubService.listTemplates(CommitSha(commit.sha))
                       snapshot <- retrieveTemplates(previous, branch, entries)
                       _        <- EitherT.fromEither[IO](snapshot.deploymentConflict.toLeft(()))
                       _ <-
                         EitherT.liftF[IO, String, ObjectId](IO.fromFuture(IO(repo.publish(pointer, snapshot))))
                     } yield snapshot.metadata
                 }
      } yield ready
      refresh.value.unsafeRunAsync {
        case Right(Right(metadata)) =>
          logger.info(s"GitHub template cache is ready at ${metadata.commit.sha} (${metadata.fileCount} files)")
          state = State(None, failed = false)
        case Right(Left(error)) =>
          logger.error(s"Problem refreshing GitHub template cache: $error")
          state = state.copy(progress = None, failed = true)
        case Left(error) =>
          logger.error("Problem refreshing GitHub template cache", error)
          state = state.copy(progress = None, failed = true)
      }
    }

  def resetCache(): Future[ResetResult] =
    if (!begin()) Future.successful(ResetResult.Busy)
    else
      repo.clear().transform {
        case Success(()) =>
          state = State(None, failed = false)
          Success(ResetResult.Cleared)
        case Failure(error) =>
          logger.error("Could not reset the GitHub template cache", error)
          state = state.copy(progress = None, resetFailed = true)
          Success(ResetResult.Failed)
      }

  private def load(id: Option[ObjectId]): Future[Option[TemplateSnapshot]] =
    id.traverse(repo.read)
}
