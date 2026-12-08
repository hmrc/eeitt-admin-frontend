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

package uk.gov.hmrc.eeittadminfrontend.connectors

import cats.effect.IO
import github4s.Github
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.atomic.AtomicInteger
import munit.FunSuite
import org.http4s.client.Client
import org.http4s.{ Header, HttpApp, Request, Response, Status }
import scala.concurrent.ExecutionContext.Implicits.global
import uk.gov.hmrc.eeittadminfrontend.deployment.{ BlobSha, CommitSha }
import uk.gov.hmrc.eeittadminfrontend.models.github.{ Authorization, BranchHead }
import uk.gov.hmrc.eeittadminfrontend.proxy.ProxyProvider

class GithubConnectorSpec extends FunSuite {
  private val helloBlob = BlobSha("3b18e512dba79e4c8300dd08aeb37f8e728b8dad")

  private def connector(respond: Request[IO] => Response[IO]): GithubConnector = {
    val auth = Authorization("fixture", "templates", "unused")
    val stub = Client.fromHttpApp(HttpApp[IO](request => IO(respond(request))))
    new GithubConnector(auth, ProxyProvider(None)) {
      override val httpClient: Client[IO] = stub
      override val gh: Github[IO] = Github[IO](stub, Some(auth.accessToken))
    }
  }

  private def json(body: String): Response[IO] =
    Response[IO](Status.Ok).withEntity(body).putHeaders(Header("Content-Type", "application/json"))

  private def etag(request: Request[IO]): Option[String] =
    request.headers.toList.collectFirst {
      case header if header.name.value.equalsIgnoreCase("If-None-Match") =>
        header.value
    }

  private def expectRight[A](result: Either[String, A]): A =
    result.fold(error => fail(s"Expected success: $error"), identity)

  private def assertError[A](result: Either[String, A], expected: String): Unit =
    result match {
      case Left(error) => assert(error.contains(expected), error)
      case Right(_)    => fail(s"Expected an error containing '$expected'")
    }

  test("send the saved ETag unchanged and treat 304 as not modified") {
    val tag = "W/\"head-1\""
    val github = connector { request =>
      assertEquals(request.uri.query.params.get("sha"), Some("main"))
      etag(request) match {
        case Some(value) =>
          assertEquals(value, tag)
          Response[IO](Status.NotModified)
        case None =>
          json(
            """[{"sha":"head-1","html_url":"https://example.test","commit":{"message":"fixture","author":{"date":"2026-01-01"}}}]"""
          ).putHeaders(Header("etag", tag))
      }

    }

    expectRight(github.branchHead(None).unsafeRunSync()) match {
      case BranchHead.Current(commit, savedTag) =>
        assertEquals(commit.sha, "head-1")
        assertEquals(savedTag, Some(tag))
      case BranchHead.NotModified => fail("Expected the initial request to return the HEAD commit")
    }
    assertEquals(github.branchHead(Some(tag)).unsafeRunSync(), Right(BranchHead.NotModified))
  }

  test("reject a commit with no template files") {
    val github = connector { _ =>
      json(
        """[{"type":"file","name":"README.md","path":"README.md","sha":"readme-sha","size":10,"url":"","git_url":"","html_url":""}]"""
      )
    }

    assertError(github.listTemplates(CommitSha("head-1")).unsafeRunSync(), "No template files")
  }

  test("fail the listing when a directory present at the pinned commit cannot be fetched") {
    val github = connector { request =>
      assertEquals(request.uri.query.params.get("ref"), Some("head-1"))
      if (request.uri.path.endsWith("/handlebars")) Response[IO](Status.ServiceUnavailable)
      else
        json(
          """[{"type":"file","name":"form.json","path":"form.json","sha":"file-sha","size":10,"url":"","git_url":"","html_url":""},{"type":"dir","name":"handlebars","path":"handlebars","sha":"dir-sha","size":0,"url":"","git_url":"","html_url":""}]"""
        )
    }

    assertError(github.listTemplates(CommitSha("head-1")).unsafeRunSync(), "handlebars")
  }
  test("retry an incomplete raw response and return only bytes matching the Git hash") {
    val attempts = new AtomicInteger()
    val github = connector { request =>
      assert(request.uri.path.endsWith(s"/git/blobs/${helloBlob.value}"))
      assert(
        request.headers.toList.exists(h =>
          h.name.value.equalsIgnoreCase("Accept") && h.value == "application/vnd.github.raw+json"
        )
      )
      val body = if (attempts.incrementAndGet() == 1) "hello" else "hello world\n"
      Response[IO](Status.Ok).withEntity(body)
    }

    assertEquals(new String(expectRight(github.getBlob(helloBlob).unsafeRunSync()), UTF_8), "hello world\n")
    assertEquals(attempts.get(), 2)
  }

  test("fail the download after the single retry if GitHub keeps returning incomplete bytes") {
    val attempts = new AtomicInteger()
    val github = connector { _ =>
      val _ = attempts.incrementAndGet()
      Response[IO](Status.Ok).withEntity("hello")
    }

    assertError(github.getBlob(helloBlob).unsafeRunSync(), "did not match")
    assertEquals(attempts.get(), 2)
  }

  test("surface bad credentials without retrying") {
    val attempts = new AtomicInteger()
    val github = connector { _ =>
      val _ = attempts.incrementAndGet()
      Response[IO](Status.Unauthorized)
    }

    assertError(github.getBlob(helloBlob).unsafeRunSync(), "401")
    assertEquals(attempts.get(), 1)
  }
}
