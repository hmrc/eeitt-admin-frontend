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

package uk.gov.hmrc.eeittadminfrontend.diff

import io.circe.Json
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec
import uk.gov.hmrc.eeittadminfrontend.deployment.{ BlobSha, CommitSha, ContentValue, GithubContent, GithubPath, MongoContent }
import uk.gov.hmrc.eeittadminfrontend.models.FormTemplateId

class DiffMakerSpec extends AnyWordSpec with Matchers {
  private def form(id: String, name: String): ContentValue =
    ContentValue.JsonContent(Json.obj("_id" -> Json.fromString(id), "name" -> Json.fromString(name)))

  "Comparing deployment templates" should {
    "match an uppercase GitHub form ID against Gform's lowercase ID without hiding other changes" in {
      val github =
        GithubContent(
          FormTemplateId("TST123"),
          form("TST123", "Test"),
          BlobSha("a"),
          CommitSha("b"),
          GithubPath.RootPath
        )
      val mongo = MongoContent(FormTemplateId("tst123"), form("tst123", "Test"), GithubPath.RootPath)

      github.fullPath shouldBe mongo.fullPath
      DiffMaker.inSync(mongo, github) shouldBe true
      DiffMaker.inSync(mongo, github.copy(content = form("TST123", "test"))) shouldBe false
      github.content shouldBe form("TST123", "Test")
    }

    "preserve case in schema IDs and payloads" in {
      val path = GithubPath.HandlebarsSchemaPath
      val github = GithubContent(FormTemplateId("TST123"), form("TST123", "Test"), BlobSha("a"), CommitSha("b"), path)
      val mongo = MongoContent(FormTemplateId("tst123"), form("tst123", "Test"), path)

      github.fullPath should not be mongo.fullPath
      DiffMaker.inSync(mongo, github) shouldBe false
    }
  }
}
