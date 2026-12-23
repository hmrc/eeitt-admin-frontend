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

import play.api.libs.json.{ Json, OFormat }

final case class DmsMetadataFileSelection(
  envelopeId: String,
  fileName: String,
  subDirectory: Option[String]
)

object DmsMetadataFileSelection {
  implicit val format: OFormat[DmsMetadataFileSelection] = Json.format[DmsMetadataFileSelection]
}

/** The incorrect values to look for in the DMS metadata files and the values to correct them to */
final case class DmsMetadataBulkUpdateCriteria(
  incorrectFormIds: List[String],
  incorrectClassificationTypes: List[String],
  correctFormId: Option[String],
  correctClassificationType: Option[String]
)

object DmsMetadataBulkUpdateCriteria {
  implicit val format: OFormat[DmsMetadataBulkUpdateCriteria] = Json.format[DmsMetadataBulkUpdateCriteria]
}

/** Creates a bulk update session in gform, which checks the envelopes in the background */
final case class DmsMetadataBulkUpdateSessionCreate(
  createdBy: String,
  uploadedFileName: Option[String],
  ticketReference: String,
  criteria: DmsMetadataBulkUpdateCriteria,
  envelopeIds: List[String]
)

object DmsMetadataBulkUpdateSessionCreate {
  implicit val format: OFormat[DmsMetadataBulkUpdateSessionCreate] = Json.format[DmsMetadataBulkUpdateSessionCreate]
}

/** A user's action on a bulk update session in gform. `selectedFiles` is used by the actions that save the selection */
final case class DmsMetadataBulkUpdateSessionAction(
  user: String,
  selectedFiles: List[DmsMetadataFileSelection] = Nil
)

object DmsMetadataBulkUpdateSessionAction {
  implicit val format: OFormat[DmsMetadataBulkUpdateSessionAction] = Json.format[DmsMetadataBulkUpdateSessionAction]
}

/** `formId` and `classificationType` are the file's values when it was read. For a file in an update result they are
  * the values before the update, and `newFormId` and `newClassificationType` the values it was updated to
  */
final case class DmsMetadataFileMatch(
  fileName: String,
  subDirectory: Option[String],
  formId: Option[String],
  classificationType: Option[String],
  matched: Boolean,
  newFormId: Option[String] = None,
  newClassificationType: Option[String] = None
) {

  /** Results saved before the new values were recorded fall back to the correct values of the bulk update, which only
    * replaced attributes that were present in the file
    */
  def formIdAfter(criteria: DmsMetadataBulkUpdateCriteria): Option[String] =
    newFormId.orElse(DmsMetadataFileMatch.updated(formId, criteria.correctFormId))

  def classificationTypeAfter(criteria: DmsMetadataBulkUpdateCriteria): Option[String] =
    newClassificationType.orElse(DmsMetadataFileMatch.updated(classificationType, criteria.correctClassificationType))
}

object DmsMetadataFileMatch {
  implicit val format: OFormat[DmsMetadataFileMatch] = Json.format[DmsMetadataFileMatch]

  /** For display only - trailing '-' or '_' separators are dropped from the sub directory prefix */
  def displayName(subDirectory: Option[String], fileName: String): String =
    subDirectory.map(_.replaceAll("[-_]+$", "")).filter(_.nonEmpty).fold(fileName)(d => s"$d/$fileName")

  private def updated(before: Option[String], correct: Option[String]): Option[String] =
    before.map(value => correct.map(_.trim).filter(_.nonEmpty).getOrElse(value))
}

final case class DmsMetadataEnvelopeMatch(
  envelopeId: String,
  files: List[DmsMetadataFileMatch],
  matched: Boolean,
  error: Option[String]
)

object DmsMetadataEnvelopeMatch {
  implicit val format: OFormat[DmsMetadataEnvelopeMatch] = Json.format[DmsMetadataEnvelopeMatch]
}

final case class DmsMetadataEnvelopeUpdateResult(
  envelopeId: String,
  updatedFiles: List[DmsMetadataFileMatch],
  workItemIds: List[String],
  error: Option[String]
)

object DmsMetadataEnvelopeUpdateResult {
  implicit val format: OFormat[DmsMetadataEnvelopeUpdateResult] = Json.format[DmsMetadataEnvelopeUpdateResult]
}

final case class DmsMetadataBulkUpdateFormData(
  incorrectFormIds: String = "",
  incorrectClassificationTypes: String = "",
  correctFormId: String = "",
  correctClassificationType: String = "",
  ticketReference: String = ""
) {
  def toCriteria: DmsMetadataBulkUpdateCriteria =
    DmsMetadataBulkUpdateCriteria(
      DmsMetadataBulkUpdateFormData.splitValues(incorrectFormIds),
      DmsMetadataBulkUpdateFormData.splitValues(incorrectClassificationTypes),
      Some(correctFormId.trim).filter(_.nonEmpty),
      Some(correctClassificationType.trim).filter(_.nonEmpty)
    )
}

object DmsMetadataBulkUpdateFormData {
  private val uuidRegex = "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}".r

  def splitValues(s: String): List[String] =
    s.split("[,\\r\\n]+").map(_.trim).filter(_.nonEmpty).distinct.toList

  /** Extracts every envelope id (UUID) from a csv / plain text upload, ignoring headers and other columns */
  def parseEnvelopeIds(content: String): List[String] =
    uuidRegex.findAllIn(content).toList.distinct
}
