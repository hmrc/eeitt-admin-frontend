/*
 * Copyright 2026 HM Revenue & Customs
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
import github4s.domain.{ Commit, Content }
import io.circe.Json
import java.util.concurrent.atomic.AtomicInteger
import munit.FunSuite
import org.mongodb.scala.bson.ObjectId
import org.mockito.Mockito.{ mock, never, times, verify, when }
import scala.concurrent.{ Await, ExecutionContext, Future, Promise }
import scala.concurrent.duration._
import uk.gov.hmrc.eeittadminfrontend.deployment.{ BlobSha, CommitSha, ContentValue, Filename, GithubContent, GithubPath }
import uk.gov.hmrc.eeittadminfrontend.models.FormTemplateId
import uk.gov.hmrc.eeittadminfrontend.models.github.{ BranchHead, TemplateSnapshot }
import uk.gov.hmrc.eeittadminfrontend.repo.TemplateSnapshotRepo
import uk.gov.hmrc.eeittadminfrontend.repo.TemplateSnapshotRepo.Pointer

class CachingServiceSpec extends FunSuite {
  private val timeout = 5.seconds
  private implicit val ec: ExecutionContext = ExecutionContext.global
  private implicit val contextShift: ContextShift[IO] = IO.contextShift(ec)

  private val first = Commit("first", "first", "", "")
  private val second = Commit("second", "second", "", "")
  private val third = Commit("third", "third", "", "")
  private val root = GithubPath.RootPath
  private val firstTag = Some("\"first\"")
  private val secondTag = Some("\"second\"")

  private def result[A](future: Future[A]): A = Await.result(future, timeout)

  private def waitFor[A](read: => A)(expected: A): Unit = {
    val deadline = timeout.fromNow
    var actual = read
    while (actual != expected && deadline.hasTimeLeft()) {
      Thread.sleep(10)
      actual = read
    }
    assertEquals(actual, expected)
  }

  private def waitForStatus(cache: CachingService, expected: CacheStatus): Unit =
    waitFor(result(cache.cacheStatus))(expected)

  private def file(name: String, sha: String): Content = Content("file", 100, name, name, sha, "", "", "")

  private def payload(id: String): (FormTemplateId, ContentValue) =
    FormTemplateId(id) -> ContentValue.JsonContent(Json.obj("_id" -> Json.fromString(id)))

  private class CacheFixture {
    val github: GithubService = mock(classOf[GithubService])
    @volatile var pointerFailure: Option[Exception] = None
    @volatile var readFailure: Option[Exception] = None
    @volatile var readGate: Future[Unit] = Future.unit
    val reads = new AtomicInteger(0)
    val repo: TemplateSnapshotRepo = new TemplateSnapshotRepo {
      private var head: Option[Pointer] = None
      private var saved: Map[ObjectId, TemplateSnapshot] = Map.empty

      def pointer: Future[Option[Pointer]] = synchronized(pointerFailure.fold(Future.successful(head))(Future.failed))
      def read(id: ObjectId): Future[TemplateSnapshot] = synchronized {
        val snapshot = saved(id)
        val _ = reads.incrementAndGet()
        readFailure.fold(readGate.map(_ => snapshot))(Future.failed)
      }
      def publish(expected: Option[Pointer], snapshot: TemplateSnapshot): Future[ObjectId] = synchronized {
        require(head == expected)
        val id = new ObjectId()
        head = Some(Pointer(id, Some(id), Some(snapshot.metadata)))
        saved = Map(id -> snapshot)
        Future.successful(id)
      }
      def clear(): Future[Unit] = synchronized {
        head = Some(Pointer(new ObjectId(), None))
        saved = Map.empty
        Future.unit
      }
    }
    val cache = new CachingService(github, repo)

    def head(tag: Option[String], commit: Commit, nextTag: Option[String]): Unit = {
      val _ = when(github.branchHead(tag)).thenReturn(EitherT.rightT[IO, String](BranchHead.Current(commit, nextTag)))
    }

    def listing(commit: Commit, files: Content*): Unit = {
      val _ = when(github.listTemplates(CommitSha(commit.sha))).thenReturn(EitherT.rightT[IO, String](files.toList))
      val _ = when(github.getCommitByPath(root, CommitSha(commit.sha))).thenReturn(EitherT.rightT[IO, String](commit))
    }

    def blob(filename: String, sha: String, id: String): Unit = {
      val _ = when(github.retrieveFormTemplate(Filename(filename), BlobSha(sha), root))
        .thenReturn(EitherT.rightT[IO, String](payload(id)))
    }

    def await(commit: Commit): Unit = waitForStatus(cache, CacheStatus.Refreshed(commit))

    def contents: Map[Filename, GithubContent] =
      result(cache.readySnapshot).getOrElse(fail("Expected a ready snapshot")).contents
  }

  test("reject mismatched blob or commit and recheck the shared snapshot published or reset by another instance") {
    val fixture = new CacheFixture
    import fixture._
    val name = Filename("form.json")
    val firstCommit = CommitSha(first.sha)
    val secondCommit = CommitSha(second.sha)
    head(None, first, firstTag)
    listing(first, file(name.value, "a"))
    blob(name.value, "a", "form")
    cache.refreshCache()
    await(first)

    assertEquals(result(cache.reviewedContent(name, firstCommit, BlobSha("a"))).map(_.blobSha), Right(BlobSha("a")))
    assert(result(cache.reviewedContent(name, firstCommit, BlobSha("b"))).isLeft)

    val otherInstance = new CachingService(github, repo)
    head(firstTag, second, secondTag)
    listing(second, file(name.value, "a"))
    otherInstance.refreshCache()
    waitForStatus(otherInstance, CacheStatus.Refreshed(second))

    assert(result(cache.reviewedContent(name, firstCommit, BlobSha("a"))).isLeft)
    assert(result(cache.reviewedContent(name, secondCommit, BlobSha("a"))).isRight)
    assertEquals(result(otherInstance.resetCache()), CachingService.ResetResult.Cleared)
    assert(result(cache.reviewedContent(name, secondCommit, BlobSha("a"))).isLeft)
  }

  test("reject a deployment if the snapshot is cleared while its contents are being read") {
    val fixture = new CacheFixture
    import fixture._
    val name = Filename("form.json")
    head(None, first, firstTag)
    listing(first, file(name.value, "a"))
    blob(name.value, "a", "form")
    cache.refreshCache()
    await(first)

    val gate = Promise[Unit]()
    readGate = gate.future
    val review = cache.reviewedContent(name, CommitSha(first.sha), BlobSha("a"))
    waitFor(reads.get())(1)
    assertEquals(result(new CachingService(github, repo).resetCache()), CachingService.ResetResult.Cleared)
    gate.success(())
    assert(result(review).isLeft)
  }

  test("refuse to use a previously read snapshot if MongoDB is unavailable") {
    val fixture = new CacheFixture
    import fixture._
    val name = Filename("form.json")
    head(None, first, firstTag)
    listing(first, file(name.value, "a"))
    blob(name.value, "a", "form")
    cache.refreshCache()
    await(first)
    assertEquals(contents.keySet, Set(name))

    val gridFsError = new java.io.IOException("GridFS unavailable")
    readFailure = Some(gridFsError)
    assertEquals(result(cache.readySnapshot.failed), gridFsError)
    assert(result(cache.reviewedContent(name, CommitSha(first.sha), BlobSha("a"))).isLeft)
    pointerFailure = Some(new java.io.IOException("MongoDB unavailable"))
    assertEquals(result(cache.cacheStatus), CacheStatus.Unavailable)
    assertEquals(
      result(cache.reviewedContent(name, CommitSha(first.sha), BlobSha("a"))),
      Left("Could not verify the template cache. Refresh the cache and review this template again.")
    )
  }
  test("limit in-flight blob downloads and advance progress as a download completes") {
    val fixture = new CacheFixture
    import fixture._
    val started = new AtomicInteger(0)
    val pending = Vector.fill(6)(Promise[Unit]())
    head(None, first, firstTag)
    listing(first, pending.indices.map(i => file(s"form-$i.json", s"blob-$i")): _*)
    pending.indices.foreach { i =>
      val _ = when(github.retrieveFormTemplate(Filename(s"form-$i.json"), BlobSha(s"blob-$i"), root))
        .thenReturn(
          EitherT.right[String](
            IO(started.incrementAndGet()).flatMap(index =>
              IO.fromFuture(IO(pending(index - 1).future)).as(payload(s"form-$i"))
            )
          )
        )
    }

    cache.refreshCache()
    waitFor(started.get())(5)
    waitForStatus(cache, CacheStatus.RefreshInProgress(0, Some(6)))
    pending.head.success(())
    waitFor(started.get())(6)
    waitForStatus(cache, CacheStatus.RefreshInProgress(1, Some(6)))
    pending.tail.foreach(_.success(()))
    await(first)
  }

  test("skip listings and blobs on 304 and reuse content by path and SHA when HEAD moves") {
    val fixture = new CacheFixture
    import fixture._
    head(None, first, firstTag)
    listing(first, file("retained.json", "a"), file("edited.json", "b"), file("removed.json", "c"))
    blob("retained.json", "a", "retained")
    blob("edited.json", "b", "edited")
    blob("removed.json", "c", "removed")
    cache.refreshCache()
    await(first)
    assertEquals(reads.get(), 0)

    val _ = when(github.branchHead(firstTag)).thenReturn(EitherT.rightT[IO, String](BranchHead.NotModified))
    cache.refreshCache()
    await(first)
    assertEquals(reads.get(), 0)
    verify(github, times(1)).listTemplates(CommitSha(first.sha))
    verify(github, times(1)).getCommitByPath(root, CommitSha(first.sha))

    head(firstTag, first, None)
    cache.refreshCache()
    await(first)
    assertEquals(reads.get(), 0)
    verify(github, times(1)).listTemplates(CommitSha(first.sha))

    head(firstTag, second, secondTag)
    listing(second, file("retained.json", "a"), file("edited.json", "d"), file("added.json", "e"))
    blob("edited.json", "d", "edited")
    blob("added.json", "e", "added")
    cache.refreshCache()
    await(second)

    assertEquals(reads.get(), 1)
    val loaded = contents
    assertEquals(loaded.keySet.map(_.value), Set("retained.json", "edited.json", "added.json"))
    assertEquals(loaded(Filename("retained.json")).commitSha, CommitSha(second.sha))
    assertEquals(loaded(Filename("edited.json")).blobSha, BlobSha("d"))
    verify(github, times(1)).retrieveFormTemplate(Filename("retained.json"), BlobSha("a"), root)
    verify(github, times(1)).getCommitByPath(root, CommitSha(second.sha))
  }

  test("retain the last completed snapshot when two files target the same lowercase form ID") {
    val fixture = new CacheFixture
    import fixture._
    head(None, first, firstTag)
    listing(first, file("old.json", "a"))
    blob("old.json", "a", "old")
    cache.refreshCache()
    await(first)
    val previousPointer = result(repo.pointer)

    head(firstTag, second, secondTag)
    listing(second, file("first.json", "b"), file("second.json", "c"))
    blob("first.json", "b", "TST123")
    blob("second.json", "c", "tst123")
    cache.refreshCache()

    waitForStatus(cache, CacheStatus.Failed(Some(CacheStatus.Refreshed(first))))
    assertEquals(result(repo.pointer), previousPointer)
  }

  test("retain the last completed snapshot during a failed refresh and retry with its ETag") {
    val fixture = new CacheFixture
    import fixture._
    head(None, first, firstTag)
    listing(first, file("old.json", "a"))
    blob("old.json", "a", "old")
    cache.refreshCache()
    await(first)

    head(firstTag, second, secondTag)
    listing(second, file("new.json", "b"))
    val pending = Promise[Either[String, (FormTemplateId, ContentValue)]]()
    val _ = when(github.retrieveFormTemplate(Filename("new.json"), BlobSha("b"), root))
      .thenReturn(EitherT(IO.fromFuture(IO(pending.future))))
    cache.refreshCache()
    cache.refreshCache()
    waitForStatus(cache, CacheStatus.RefreshInProgress(0, Some(1)))
    assertEquals(result(cache.readySnapshot), None)
    pending.success(Left("Blob request failed"))
    waitForStatus(cache, CacheStatus.Failed(Some(CacheStatus.Refreshed(first))))
    assertEquals(contents.keySet, Set(Filename("old.json")))
    verify(github, times(1)).branchHead(firstTag)

    blob("new.json", "b", "new")
    cache.refreshCache()
    await(second)
    verify(github, times(2)).branchHead(firstTag)
    verify(github, never()).branchHead(secondTag)
    assertEquals(contents.keySet, Set(Filename("new.json")))
  }

  test("finish at the captured commit when HEAD moves during refresh") {
    val fixture = new CacheFixture
    import fixture._
    head(None, second, secondTag)
    head(secondTag, third, None)
    listing(second, file("form.json", "b"))
    val pending = Promise[Either[String, (FormTemplateId, ContentValue)]]()
    val _ = when(github.retrieveFormTemplate(Filename("form.json"), BlobSha("b"), root))
      .thenReturn(EitherT(IO.fromFuture(IO(pending.future))))
    cache.refreshCache()
    waitForStatus(cache, CacheStatus.RefreshInProgress(0, Some(1)))
    pending.success(Right(payload("form")))
    await(second)
    verify(github, never()).branchHead(secondTag)
    verify(github).listTemplates(CommitSha(second.sha))
    verify(github).getCommitByPath(root, CommitSha(second.sha))

    listing(third, file("form.json", "c"))
    blob("form.json", "c", "form")
    cache.refreshCache()
    await(third)
    assertEquals(contents(Filename("form.json")).blobSha, BlobSha("c"))
  }

  test("reuse persisted data after restart and download again only after an explicit reset") {
    val fixture = new CacheFixture
    import fixture._
    head(None, first, firstTag)
    listing(first, file("form.json", "a"))
    blob("form.json", "a", "form")
    cache.refreshCache()
    await(first)

    val restarted = new CachingService(github, repo)
    assertEquals(result(restarted.cacheStatus), CacheStatus.Refreshed(first))
    assertEquals(reads.get(), 0)
    val _ = when(github.branchHead(firstTag)).thenReturn(EitherT.rightT[IO, String](BranchHead.NotModified))
    restarted.refreshCache()
    waitForStatus(restarted, CacheStatus.Refreshed(first))
    assertEquals(result(restarted.readySnapshot).map(_.contents), Some(contents))
    assertEquals(reads.get(), 2)
    verify(github, times(1)).listTemplates(CommitSha(first.sha))
    verify(github, times(1)).retrieveFormTemplate(Filename("form.json"), BlobSha("a"), root)

    assertEquals(result(restarted.resetCache()), CachingService.ResetResult.Cleared)
    assertEquals(result(restarted.cacheStatus), CacheStatus.Uninitialized)
    assertEquals(result(cache.readySnapshot), None)
    verify(github, times(1)).branchHead(None)

    restarted.refreshCache()
    waitForStatus(restarted, CacheStatus.Refreshed(first))
    verify(github, times(2)).retrieveFormTemplate(Filename("form.json"), BlobSha("a"), root)
  }
}
