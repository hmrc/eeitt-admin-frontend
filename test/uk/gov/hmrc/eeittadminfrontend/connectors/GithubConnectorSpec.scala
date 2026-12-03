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
import org.http4s.client.Client
import org.http4s.{ Header, HttpApp, Request, Response, Status }
import org.scalatest.EitherValues
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import scala.concurrent.ExecutionContext.Implicits.global
import uk.gov.hmrc.eeittadminfrontend.deployment.CommitSha
import uk.gov.hmrc.eeittadminfrontend.models.github.{ Authorization, BranchHead }
import uk.gov.hmrc.eeittadminfrontend.proxy.ProxyProvider

class GithubConnectorSpec extends AnyWordSpec with Matchers with EitherValues {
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

  "GitHub refresh requests" should {
    "send the saved ETag unchanged and treat 304 as not modified" in {
      val tag = "W/\"head-1\""
      val github = connector { request =>
        request.uri.query.params.get("sha") shouldBe Some("main")
        etag(request) match {
          case Some(value) =>
            value shouldBe tag
            Response[IO](Status.NotModified)
          case None =>
            json(
              """[{"sha":"head-1","html_url":"https://example.test","commit":{"message":"fixture","author":{"date":"2026-01-01"}}}]"""
            ).putHeaders(Header("etag", tag))
        }
      }

      github.branchHead(None).unsafeRunSync().value match {
        case BranchHead.Current(commit, savedTag) =>
          commit.sha shouldBe "head-1"
          savedTag shouldBe Some(tag)
        case BranchHead.NotModified => fail("Expected the initial request to return the HEAD commit")
      }
      github.branchHead(Some(tag)).unsafeRunSync() shouldBe Right(BranchHead.NotModified)
    }

    "fail the listing when a directory present at the pinned commit cannot be fetched" in {
      val github = connector { request =>
        request.uri.query.params.get("ref") shouldBe Some("head-1")
        if (request.uri.path.endsWith("/handlebars")) Response[IO](Status.ServiceUnavailable)
        else
          json(
            """[{"type":"file","name":"form.json","path":"form.json","sha":"file-sha","size":10,"url":"","git_url":"","html_url":""},{"type":"dir","name":"handlebars","path":"handlebars","sha":"dir-sha","size":0,"url":"","git_url":"","html_url":""}]"""
          )
      }

      github.listTemplates(CommitSha("head-1")).unsafeRunSync().left.value should include("handlebars")
    }
  }
}
