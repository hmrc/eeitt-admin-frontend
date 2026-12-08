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

package uk.gov.hmrc.eeittadminfrontend.models.github

import cats.syntax.all._
import github4s.domain.Commit
import play.api.libs.json._
import uk.gov.hmrc.eeittadminfrontend.deployment.{ BlobSha, CommitSha, ContentValue, Filename, GithubContent, GithubPath }
import uk.gov.hmrc.eeittadminfrontend.models.FormTemplateId

case class TemplateSnapshot(commit: Commit, etag: Option[String], contents: Map[Filename, GithubContent]) {
  def metadata: TemplateSnapshot.Metadata = TemplateSnapshot.Metadata(commit, etag, contents.size)

  lazy val deploymentConflict: Option[String] =
    contents.toList
      .filter { case (_, entry) => entry.path == GithubPath.RootPath }
      .groupMap { case (_, entry) => entry.deploymentId.value } { case (filename, _) => filename.value }
      .toList
      .sortBy(_._1)
      .collectFirst {
        case (id, files) if files.size > 1 =>
          s"GitHub form templates target the same deployment ID '$id': ${files.sorted.mkString(", ")}"
      }
}

object TemplateSnapshot {
  private case class StoredTemplate(
    filename: String,
    templateId: String,
    blobSha: String,
    commitSha: String,
    directory: String,
    content: String
  ) {
    def restore: Either[String, (Filename, GithubContent)] = {
      val name = Filename(filename)
      val path = GithubPath(directory)
      val payload =
        if (name.isJson) io.circe.parser.parse(content).leftMap(_.message).map(ContentValue.JsonContent.apply)
        else Right(ContentValue.TextContent(content))
      payload.map(value =>
        name -> GithubContent(FormTemplateId(templateId), value, BlobSha(blobSha), CommitSha(commitSha), path)
      )
    }
  }

  private case class StoredSnapshot(commit: Commit, etag: Option[String], templates: List[StoredTemplate])
  private implicit val commitFormat: OFormat[Commit] = Json.format[Commit]
  case class Metadata(commit: Commit, etag: Option[String], fileCount: Int)
  implicit val metadataFormat: OFormat[Metadata] = Json.format[Metadata]
  private implicit val storedTemplateFormat: OFormat[StoredTemplate] = Json.format[StoredTemplate]
  private implicit val storedSnapshotFormat: OFormat[StoredSnapshot] = Json.format[StoredSnapshot]

  def write(snapshot: TemplateSnapshot): JsValue = Json.toJson(
    StoredSnapshot(
      snapshot.commit,
      snapshot.etag,
      snapshot.contents.toList.map { case (filename, entry) =>
        val payload = entry.content match {
          case ContentValue.JsonContent(json) => json.noSpaces
          case ContentValue.TextContent(text) => text
        }
        StoredTemplate(
          filename.value,
          entry.formTemplateId.value,
          entry.blobSha.value,
          entry.commitSha.value,
          GithubPath.asPath(entry.path),
          payload
        )
      }
    )
  )

  def read(value: JsValue): JsResult[TemplateSnapshot] =
    value.validate[StoredSnapshot].flatMap { snapshot =>
      snapshot.templates.traverse(_.restore) match {
        case Right(templates) if templates.map(_._1).distinct.size == templates.size =>
          JsSuccess(TemplateSnapshot(snapshot.commit, snapshot.etag, templates.toMap))
        case Right(_)    => JsError("Stored GitHub templates have duplicate filenames")
        case Left(error) => JsError(s"Invalid cached template JSON: $error")
      }
    }
}
