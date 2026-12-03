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

sealed trait CacheStatus

object CacheStatus {
  case object Uninitialized extends CacheStatus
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

  private case class Cached(id: ObjectId, snapshot: TemplateSnapshot) {
    def status: CacheStatus.Refreshed = CacheStatus.Refreshed(snapshot.commit)
  }
  private case class Progress(completed: AtomicInteger, total: Option[Int])
  private case class State(
    snapshot: Option[Cached],
    progress: Option[Progress],
    failed: Boolean,
    resetFailed: Boolean = false
  )
}

class CachingService @Inject() (githubService: GithubService, repo: TemplateSnapshotRepo)(implicit
  ec: ExecutionContext
) {
  import CachingService._

  private val logger: Logger = LoggerFactory.getLogger(getClass)
  private implicit val contextShift: ContextShift[IO] = IO.contextShift(ec)
  private val maxConcurrentBlobDownloads = 5L
  @volatile private var state = State(None, None, failed = false)

  def githubContents: List[(Filename, GithubContent)] = state.snapshot.fold(List.empty[(Filename, GithubContent)])(
    _.snapshot.contents.toList
  )

  def githubContent(filename: Filename): Option[GithubContent] =
    state.snapshot.flatMap(_.snapshot.contents.get(filename))

  def readySnapshot: Option[TemplateSnapshot] = state match {
    case State(Some(cached), None, _, _) => Some(cached.snapshot)
    case _                               => None
  }

  def refreshedStatus: Option[CacheStatus.Refreshed] =
    readySnapshot.map(snapshot => CacheStatus.Refreshed(snapshot.commit))

  def reviewedContent(filename: Filename, commit: CommitSha, blob: BlobSha): Future[Either[String, GithubContent]] =
    loadSnapshotFromStore(state.snapshot).transform {
      case Success(cached) =>
        val content = cached
          .filter(_.snapshot.commit.sha == commit.value)
          .flatMap(_.snapshot.contents.get(filename))
          .filter(_.blobSha == blob)
        if (content.isEmpty)
          logger.warn(
            s"Deployment blocked: ${filename.value} no longer matches reviewed commit ${commit.value} and blob ${blob.value}"
          )
        Success(content.toRight("The template cache has changed. Refresh the cache and review this template again."))
      case Failure(error) =>
        logger.error(s"Deployment blocked: could not verify the shared template cache for ${filename.value}", error)
        Success(Left("Could not verify the template cache. Refresh the cache and review this template again."))
    }

  def cacheStatus: CacheStatus = state match {
    case State(_, Some(progress), _, _) =>
      CacheStatus.RefreshInProgress(progress.completed.get(), progress.total)
    case State(previous, None, _, true)        => CacheStatus.ResetFailed(previous.map(_.status))
    case State(previous, None, true, _)        => CacheStatus.Failed(previous.map(_.status))
    case State(Some(snapshot), None, false, _) => snapshot.status
    case State(None, None, false, _)           => CacheStatus.Uninitialized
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
      state = state.copy(progress = Some(Progress(new AtomicInteger(0), None)), failed = false, resetFailed = false)
      true
    }
  }

  def refreshCache(): Unit =
    if (begin()) {
      val refresh = for {
        pointer  <- EitherT.liftF[IO, String, Option[TemplateSnapshotRepo.Pointer]](IO.fromFuture(IO(repo.pointer)))
        previous <- EitherT.liftF(restore(pointer.flatMap(_.current)))
        head     <- githubService.branchHead(previous.flatMap(_.snapshot.etag))
        cached <- head match {
                    case BranchHead.NotModified =>
                      EitherT.fromOption[IO](previous, "GitHub returned 304 without a cached snapshot")
                    case BranchHead.Current(commit, etag) if previous.exists(_.snapshot.commit.sha == commit.sha) =>
                      EitherT.fromOption[IO](
                        previous.map(entry => entry.copy(snapshot = entry.snapshot.copy(etag = etag))),
                        "Missing cached GitHub snapshot"
                      )
                    case branch @ BranchHead.Current(commit, _) =>
                      for {
                        entries  <- githubService.listTemplates(CommitSha(commit.sha))
                        snapshot <- retrieveTemplates(previous.map(_.snapshot), branch, entries)
                        stored <-
                          EitherT.liftF[IO, String, ObjectId](IO.fromFuture(IO(repo.publish(pointer, snapshot))))
                      } yield Cached(stored, snapshot)
                  }
      } yield cached
      refresh.value.unsafeRunAsync {
        case Right(Right(cached @ Cached(_, snapshot))) =>
          logger.info(s"GitHub template cache is ready at ${snapshot.commit.sha} (${snapshot.contents.size} files)")
          state = State(Some(cached), None, failed = false)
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
          state = State(None, None, failed = false)
          Success(ResetResult.Cleared)
        case Failure(error) =>
          logger.error("Could not reset the GitHub template cache", error)
          state = state.copy(progress = None, resetFailed = true)
          Success(ResetResult.Failed)
      }

  def syncSnapshot(): Future[Unit] = {
    val before = state
    if (before.progress.isDefined) Future.unit
    else
      loadSnapshotFromStore(before.snapshot).transform {
        case Success(cached) =>
          synchronized {
            if ((state eq before) && before.snapshot.map(_.id) != cached.map(_.id))
              state = State(cached, None, failed = false)
          }
          Success(())
        case Failure(error) =>
          logger.error("Could not load the persisted GitHub template cache", error)
          synchronized {
            if (state eq before) state = before.copy(failed = true)
          }
          Success(())
      }
  }

  private def loadSnapshotFromStore(known: Option[Cached]): Future[Option[Cached]] =
    repo.pointer.flatMap(pointer => load(pointer.flatMap(_.current), known))

  private def load(id: Option[ObjectId], known: Option[Cached]): Future[Option[Cached]] =
    id.traverse { current =>
      known.filter(_.id == current) match {
        case Some(cached) => Future.successful(cached)
        case None         => repo.read(current).map(Cached(current, _))
      }
    }

  private def restore(id: Option[ObjectId]): IO[Option[Cached]] =
    IO.fromFuture(IO(load(id, state.snapshot))).map { cached =>
      state = state.copy(snapshot = cached)
      cached
    }
}
