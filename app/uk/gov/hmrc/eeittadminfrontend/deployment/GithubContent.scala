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

package uk.gov.hmrc.eeittadminfrontend.deployment

import java.util.Locale
import uk.gov.hmrc.eeittadminfrontend.deployment.GithubPath.asPath
import uk.gov.hmrc.eeittadminfrontend.models.FormTemplateId

case class GithubContent(
  formTemplateId: FormTemplateId,
  content: ContentValue,
  blobSha: BlobSha,
  commitSha: CommitSha,
  path: GithubPath
) {
  val deploymentId: FormTemplateId = path match {
    case GithubPath.RootPath => FormTemplateId(formTemplateId.value.toLowerCase(Locale.ROOT))
    case _                   => formTemplateId
  }

  val fullPath: FullPath = FullPath(s"${asPath(path)}${deploymentId.value}")

  def comparisonContent: ContentValue = (path, content) match {
    case (GithubPath.RootPath, ContentValue.JsonContent(json)) =>
      ContentValue.JsonContent(
        json.mapObject(obj => obj("_id").fold(obj)(id => obj.add("_id", id.mapString(_.toLowerCase(Locale.ROOT)))))
      )
    case _ => content
  }
}
