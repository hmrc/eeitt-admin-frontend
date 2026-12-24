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

package uk.gov.hmrc.eeittadminfrontend.models.sdes

import org.scalatest.matchers.must.Matchers
import org.scalatest.wordspec.AnyWordSpecLike

class DmsMetadataBulkUpdateFormDataSpec extends AnyWordSpecLike with Matchers {

  "parseEnvelopeIds" should {
    "extract distinct envelope ids from csv content, ignoring headers and other columns" in {
      val csv =
        """envelopeId,formTemplateId
          |"79b819f3-82ca-419b-b0f7-83015449fb89",ctf
          |5b40d0aa-573e-4feb-af47-0fd6356a0da5,ctf
          |79b819f3-82ca-419b-b0f7-83015449fb89,ctf
          |not-an-id
          |""".stripMargin
      DmsMetadataBulkUpdateFormData.parseEnvelopeIds(csv) mustBe List(
        "79b819f3-82ca-419b-b0f7-83015449fb89",
        "5b40d0aa-573e-4feb-af47-0fd6356a0da5"
      )
    }
  }

  "toCriteria" should {
    "split comma and new line separated values and drop blank correct values" in {
      val formData = DmsMetadataBulkUpdateFormData("CTF, ABC\r\nDEF\n", "", " ", "NEW-QUEUE ")
      formData.toCriteria mustBe DmsMetadataBulkUpdateCriteria(
        List("CTF", "ABC", "DEF"),
        Nil,
        None,
        Some("NEW-QUEUE")
      )
    }
  }
}
