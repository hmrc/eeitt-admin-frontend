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
import org.mongodb.scala.bson.ObjectId
import org.mockito.Mockito.{ never, times, verify, when }
import org.scalatest.Assertion
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{ Millis, Seconds, Span }
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.mockito.MockitoSugar
import scala.concurrent.{ ExecutionContext, Future, Promise }
import uk.gov.hmrc.eeittadminfrontend.deployment.{ BlobSha, CommitSha, ContentValue, Filename, GithubPath }
import uk.gov.hmrc.eeittadminfrontend.models.FormTemplateId
import uk.gov.hmrc.eeittadminfrontend.models.github.{ BranchHead, TemplateSnapshot }
import uk.gov.hmrc.eeittadminfrontend.repo.TemplateSnapshotRepo
import uk.gov.hmrc.eeittadminfrontend.repo.TemplateSnapshotRepo.Pointer

class CachingServiceSpec extends AnyWordSpec with Matchers with Eventually with ScalaFutures with MockitoSugar {
  override implicit val patienceConfig: PatienceConfig = PatienceConfig(Span(5, Seconds), Span(10, Millis))
  private implicit val ec: ExecutionContext = ExecutionContext.global
  private implicit val contextShift: ContextShift[IO] = IO.contextShift(ec)

  private val first = Commit("first", "first", "", "")
  private val second = Commit("second", "second", "", "")
  private val third = Commit("third", "third", "", "")
  private val root = GithubPath.RootPath
  private val firstTag = Some("\"first\"")
  private val secondTag = Some("\"second\"")

  private def file(name: String, sha: String): Content = Content("file", 100, name, name, sha, "", "", "")

  private def payload(id: String): (FormTemplateId, ContentValue) =
    FormTemplateId(id) -> ContentValue.JsonContent(Json.obj("_id" -> Json.fromString(id)))

  private class Fixture {
    val github: GithubService = mock[GithubService]
    @volatile var pointerFailure: Option[Exception] = None
    val repo: TemplateSnapshotRepo = new TemplateSnapshotRepo {
      private var head: Option[Pointer] = None
      private var saved: Map[ObjectId, TemplateSnapshot] = Map.empty

      def pointer: Future[Option[Pointer]] = synchronized(pointerFailure.fold(Future.successful(head))(Future.failed))
      def read(id: ObjectId): Future[TemplateSnapshot] = synchronized(Future.successful(saved(id)))
      def publish(expected: Option[Pointer], snapshot: TemplateSnapshot): Future[ObjectId] = synchronized {
        require(head == expected)
        val id = new ObjectId()
        head = Some(Pointer(id, Some(id)))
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

    def await(commit: Commit): Assertion = eventually {
      cache.cacheStatus shouldBe CacheStatus.Refreshed(commit)
    }
  }

  "Resolving a reviewed template for deployment" should {
    "reject mismatched blob or commit and recheck the shared snapshot published or reset by another instance" in {
      val fixture = new Fixture
      import fixture._
      val name = Filename("form.json")
      val firstCommit = CommitSha(first.sha)
      val secondCommit = CommitSha(second.sha)
      head(None, first, firstTag)
      listing(first, file(name.value, "a"))
      blob(name.value, "a", "form")
      cache.refreshCache()
      await(first)

      cache.reviewedContent(name, firstCommit, BlobSha("a")).futureValue.map(_.blobSha) shouldBe Right(BlobSha("a"))
      cache.reviewedContent(name, firstCommit, BlobSha("b")).futureValue.isLeft shouldBe true

      val otherInstance = new CachingService(github, repo)
      head(firstTag, second, secondTag)
      listing(second, file(name.value, "a"))
      otherInstance.refreshCache()
      eventually {
        otherInstance.cacheStatus shouldBe CacheStatus.Refreshed(second)
      }

      cache.reviewedContent(name, firstCommit, BlobSha("a")).futureValue.isLeft shouldBe true
      cache.reviewedContent(name, secondCommit, BlobSha("a")).futureValue.isRight shouldBe true
      otherInstance.resetCache().futureValue shouldBe CachingService.ResetResult.Cleared
      cache.reviewedContent(name, secondCommit, BlobSha("a")).futureValue.isLeft shouldBe true
    }

    "refuse to resolve a write from memory if MongoDB is unavailable" in {
      val fixture = new Fixture
      import fixture._
      val name = Filename("form.json")
      head(None, first, firstTag)
      listing(first, file(name.value, "a"))
      blob(name.value, "a", "form")
      cache.refreshCache()
      await(first)

      pointerFailure = Some(new java.io.IOException("MongoDB unavailable"))
      cache.githubContent(name).isDefined shouldBe true
      cache.reviewedContent(name, CommitSha(first.sha), BlobSha("a")).futureValue shouldBe
        Left("Could not verify the template cache. Refresh the cache and review this template again.")
    }
  }

  "Refreshing the GitHub template cache" should {
    "limit in-flight blob downloads and advance progress as a download completes" in {
      val fixture = new Fixture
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
      eventually {
        started.get() shouldBe 5
        cache.cacheStatus shouldBe CacheStatus.RefreshInProgress(0, Some(6))
      }
      pending.head.success(())
      eventually {
        started.get() shouldBe 6
        cache.cacheStatus shouldBe CacheStatus.RefreshInProgress(1, Some(6))
      }
      pending.tail.foreach(_.success(()))
      await(first)
    }

    "skip listings and blobs on 304 and reuse content by path and SHA when HEAD moves" in {
      val fixture = new Fixture
      import fixture._
      head(None, first, firstTag)
      listing(first, file("retained.json", "a"), file("edited.json", "b"), file("removed.json", "c"))
      blob("retained.json", "a", "retained")
      blob("edited.json", "b", "edited")
      blob("removed.json", "c", "removed")
      cache.refreshCache()
      await(first)

      val _ = when(github.branchHead(firstTag)).thenReturn(EitherT.rightT[IO, String](BranchHead.NotModified))
      cache.refreshCache()
      await(first)
      verify(github, times(1)).listTemplates(CommitSha(first.sha))
      verify(github, times(1)).getCommitByPath(root, CommitSha(first.sha))

      head(firstTag, second, secondTag)
      listing(second, file("retained.json", "a"), file("edited.json", "d"), file("added.json", "e"))
      blob("edited.json", "d", "edited")
      blob("added.json", "e", "added")
      cache.refreshCache()
      await(second)

      cache.githubContents.map(_._1.value).toSet shouldBe Set("retained.json", "edited.json", "added.json")
      cache.githubContent(Filename("retained.json")).map(_.commitSha) shouldBe Some(CommitSha(second.sha))
      cache.githubContent(Filename("edited.json")).map(_.blobSha) shouldBe Some(BlobSha("d"))
      verify(github, times(1)).retrieveFormTemplate(Filename("retained.json"), BlobSha("a"), root)
      verify(github, times(1)).getCommitByPath(root, CommitSha(second.sha))
    }

    "retain the last completed snapshot during a failed refresh and retry with its ETag" in {
      val fixture = new Fixture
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
      eventually {
        cache.cacheStatus shouldBe CacheStatus.RefreshInProgress(0, Some(1))
      }
      cache.githubContents.map(_._1.value) shouldBe List("old.json")
      cache.refreshedStatus shouldBe None
      pending.success(Left("Blob request failed"))
      eventually {
        cache.cacheStatus shouldBe CacheStatus.Failed(Some(CacheStatus.Refreshed(first)))
      }
      cache.githubContents.map(_._1.value) shouldBe List("old.json")
      cache.refreshedStatus shouldBe Some(CacheStatus.Refreshed(first))
      verify(github, times(1)).branchHead(firstTag)

      blob("new.json", "b", "new")
      cache.refreshCache()
      await(second)
      verify(github, times(2)).branchHead(firstTag)
      verify(github, never()).branchHead(secondTag)
      cache.githubContents.map(_._1.value) shouldBe List("new.json")
    }

    "finish at the captured commit when HEAD moves during refresh" in {
      val fixture = new Fixture
      import fixture._
      head(None, second, secondTag)
      head(secondTag, third, None)
      listing(second, file("form.json", "b"))
      val pending = Promise[Either[String, (FormTemplateId, ContentValue)]]()
      val _ = when(github.retrieveFormTemplate(Filename("form.json"), BlobSha("b"), root))
        .thenReturn(EitherT(IO.fromFuture(IO(pending.future))))
      cache.refreshCache()
      eventually {
        cache.cacheStatus shouldBe CacheStatus.RefreshInProgress(0, Some(1))
      }
      pending.success(Right(payload("form")))
      await(second)
      verify(github, never()).branchHead(secondTag)
      verify(github).listTemplates(CommitSha(second.sha))
      verify(github).getCommitByPath(root, CommitSha(second.sha))

      listing(third, file("form.json", "c"))
      blob("form.json", "c", "form")
      cache.refreshCache()
      await(third)
      cache.githubContent(Filename("form.json")).map(_.blobSha) shouldBe Some(BlobSha("c"))
    }

    "reuse persisted data after restart and download again only after an explicit reset" in {
      val fixture = new Fixture
      import fixture._
      head(None, first, firstTag)
      listing(first, file("form.json", "a"))
      blob("form.json", "a", "form")
      cache.refreshCache()
      await(first)

      val restarted = new CachingService(github, repo)
      val _ = when(github.branchHead(firstTag)).thenReturn(EitherT.rightT[IO, String](BranchHead.NotModified))
      restarted.refreshCache()
      eventually {
        restarted.cacheStatus shouldBe CacheStatus.Refreshed(first)
      }
      restarted.githubContent(Filename("form.json")) shouldBe cache.githubContent(Filename("form.json"))
      verify(github, times(1)).listTemplates(CommitSha(first.sha))
      verify(github, times(1)).retrieveFormTemplate(Filename("form.json"), BlobSha("a"), root)

      restarted.resetCache().futureValue shouldBe CachingService.ResetResult.Cleared
      restarted.cacheStatus shouldBe CacheStatus.Uninitialized
      cache.syncSnapshot().futureValue
      cache.githubContents shouldBe empty
      verify(github, times(1)).branchHead(None)

      restarted.refreshCache()
      eventually {
        restarted.cacheStatus shouldBe CacheStatus.Refreshed(first)
      }
      verify(github, times(2)).retrieveFormTemplate(Filename("form.json"), BlobSha("a"), root)
    }
  }
}
