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

import play.api.libs.json.{ Format, JsError, JsString, JsSuccess, Json, OFormat, Reads, Writes }

import java.time.{ Duration, Instant }

sealed abstract class DmsMetadataBulkUpdateStatus(val value: String, val label: String, val tagClass: String)

object DmsMetadataBulkUpdateStatus {
  case object Checking extends DmsMetadataBulkUpdateStatus("Checking", "Checking envelopes", "govuk-tag--light-blue")
  case object InReview extends DmsMetadataBulkUpdateStatus("InReview", "In review", "govuk-tag--blue")
  case object Submitting extends DmsMetadataBulkUpdateStatus("Submitting", "Submitting", "govuk-tag--yellow")
  case object Submitted extends DmsMetadataBulkUpdateStatus("Submitted", "Submitted", "govuk-tag--green")
  case object Cancelled extends DmsMetadataBulkUpdateStatus("Cancelled", "Cancelled", "govuk-tag--grey")
  case object Failed extends DmsMetadataBulkUpdateStatus("Failed", "Failed", "govuk-tag--red")

  val values: List[DmsMetadataBulkUpdateStatus] = List(Checking, InReview, Submitting, Submitted, Cancelled, Failed)

  /** Statuses in which a background job is working through the envelopes */
  val running: List[DmsMetadataBulkUpdateStatus] = List(Checking, Submitting)

  implicit val format: Format[DmsMetadataBulkUpdateStatus] = Format(
    Reads {
      case JsString(s) =>
        values
          .find(_.value == s)
          .fold[play.api.libs.json.JsResult[DmsMetadataBulkUpdateStatus]](
            JsError(s"Unknown status '$s'")
          )(JsSuccess(_))
      case other => JsError(s"Expected status string, got $other")
    },
    Writes(status => JsString(status.value))
  )
}

/** Denormalised progress counts, so the session list does not need to load every match and result */
final case class DmsMetadataBulkUpdateCounts(
  checked: Int = 0,
  files: Int = 0,
  matchedFiles: Int = 0,
  selectedFiles: Int = 0,
  submittingEnvelopes: Int = 0,
  processed: Int = 0,
  failed: Int = 0
)

object DmsMetadataBulkUpdateCounts {
  implicit val format: OFormat[DmsMetadataBulkUpdateCounts] =
    Json.using[Json.WithDefaultValues].format[DmsMetadataBulkUpdateCounts]
}

/** The fields needed to list sessions. Sessions are stored by gform */
final case class DmsMetadataBulkUpdateSessionSummary(
  _id: String,
  createdBy: String,
  createdAt: Instant,
  lastUpdatedBy: String,
  lastUpdated: Instant,
  uploadedFileName: Option[String],
  ticketReference: String,
  criteria: DmsMetadataBulkUpdateCriteria,
  envelopeCount: Int = 0,
  status: DmsMetadataBulkUpdateStatus,
  counts: DmsMetadataBulkUpdateCounts = DmsMetadataBulkUpdateCounts()
)

object DmsMetadataBulkUpdateSessionSummary {
  implicit val format: OFormat[DmsMetadataBulkUpdateSessionSummary] =
    Json.using[Json.WithDefaultValues].format[DmsMetadataBulkUpdateSessionSummary]
}

/** @param pendingMatches matches found so far by an in-progress check, which replace `matches` once complete
  * @param inFlightEnvelopeIds envelopes currently being submitted. If a submission is interrupted these are recorded
  *                            as outcome unknown rather than being resent
  * @param jobHeartbeat updated by the background job as it progresses, used to detect an interrupted job
  */
final case class DmsMetadataBulkUpdateSession(
  _id: String,
  createdBy: String,
  createdAt: Instant,
  lastUpdatedBy: String,
  lastUpdated: Instant,
  uploadedFileName: Option[String],
  ticketReference: String,
  criteria: DmsMetadataBulkUpdateCriteria,
  envelopeIds: List[String],
  envelopeCount: Int = 0,
  matches: List[DmsMetadataEnvelopeMatch] = Nil,
  pendingMatches: List[DmsMetadataEnvelopeMatch] = Nil,
  lastCheckedAt: Option[Instant] = None,
  selectedFiles: List[DmsMetadataFileSelection] = Nil,
  status: DmsMetadataBulkUpdateStatus,
  results: List[DmsMetadataEnvelopeUpdateResult] = Nil,
  inFlightEnvelopeIds: List[String] = Nil,
  jobHeartbeat: Option[Instant] = None,
  counts: DmsMetadataBulkUpdateCounts = DmsMetadataBulkUpdateCounts()
) {
  def fileCount: Int = matches.map(_.files.size).sum
  def matchedFileCount: Int = matches.map(_.files.count(_.matched)).sum
  def failedResultCount: Int = results.count(_.error.isDefined)
  def isSelected(envelopeId: String, file: DmsMetadataFileMatch): Boolean =
    selectedFileSet(DmsMetadataFileSelection(envelopeId, file.fileName, file.subDirectory))
  private lazy val selectedFileSet: Set[DmsMetadataFileSelection] = selectedFiles.toSet

  /** The selected files of an envelope, with their values when they were reviewed */
  def reviewedFiles(envelopeId: String): List[DmsMetadataFileMatch] =
    matches.filter(_.envelopeId == envelopeId).flatMap(_.files.filter(isSelected(envelopeId, _)))
  def allFiles: List[DmsMetadataFileSelection] =
    matches.flatMap(m => m.files.map(f => DmsMetadataFileSelection(m.envelopeId, f.fileName, f.subDirectory)))
  def isStalled(now: Instant): Boolean = {
    val staleBefore = now.minus(DmsMetadataBulkUpdateSession.stalledAfter)
    DmsMetadataBulkUpdateStatus.running.contains(status) && jobHeartbeat.forall(_.isBefore(staleBefore))
  }

  def reviewPageCount: Int =
    math.max(1, math.ceil(matches.size.toDouble / DmsMetadataBulkUpdateSession.reviewPageSize).toInt)

  def reviewPage(page: Int): List[DmsMetadataEnvelopeMatch] =
    matches.slice(
      page * DmsMetadataBulkUpdateSession.reviewPageSize,
      (page + 1) * DmsMetadataBulkUpdateSession.reviewPageSize
    )

  /** Applies the choices posted from one review page, keeping the selection of files shown on other pages */
  def mergeSelection(posted: List[(DmsMetadataFileSelection, Boolean)]): List[DmsMetadataFileSelection] = {
    val shown = posted.map(_._1).toSet
    val chosen = posted.collect { case (file, true) => file }.toSet
    allFiles.filter(file => if (shown(file)) chosen(file) else selectedFileSet(file))
  }
}

object DmsMetadataBulkUpdateSession {

  /** A running job that has not made progress for this long is shown as interrupted, and can be resumed. This must
    * match gform's DmsMetadataBulkUpdateJob.stalledAfter, as gform only allows a stalled job to be resumed
    */
  val stalledAfter: Duration = Duration.ofMinutes(5)

  /** Up to this many pages, every page number is shown */
  val showAllPagesUpTo = 7

  /** The page numbers (zero based) to link to. Every page is shown when there are only a few, otherwise this follows
    * the GOV.UK pagination pattern: the first and last pages, the current page and those either side of it. None
    * marks a gap shown as an ellipsis; a gap of a single page shows that page instead.
    */
  def paginationItems(current: Int, pageCount: Int): List[Option[Int]] =
    if (pageCount <= showAllPagesUpTo) (0 until pageCount).toList.map(Some(_))
    else ellipsisPaginationItems(current, pageCount)

  private def ellipsisPaginationItems(current: Int, pageCount: Int): List[Option[Int]] = {
    val shown = (Set(0, pageCount - 1) ++ (current - 1 to current + 1)).filter(p => p >= 0 && p < pageCount)
    val withSingleGapsFilled = shown ++ shown.filter(p => !shown(p + 1) && shown(p + 2)).map(_ + 1)
    withSingleGapsFilled.toList.sorted
      .foldLeft(List.empty[Option[Int]]) {
        case (acc @ (Some(prev) :: _), p) if p > prev + 1 => Some(p) :: None :: acc
        case (acc, p)                                     => Some(p) :: acc
      }
      .reverse
  }

  /** Number of envelopes shown on each page of the review */
  val reviewPageSize = 100

  /** Selects every matched file, the default before the user changes the selection */
  def matchedFiles(matches: List[DmsMetadataEnvelopeMatch]): List[DmsMetadataFileSelection] =
    for {
      m <- matches
      f <- m.files if f.matched
    } yield DmsMetadataFileSelection(m.envelopeId, f.fileName, f.subDirectory)

  implicit val format: OFormat[DmsMetadataBulkUpdateSession] =
    Json.using[Json.WithDefaultValues].format[DmsMetadataBulkUpdateSession]
}
