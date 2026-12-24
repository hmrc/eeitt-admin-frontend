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

package uk.gov.hmrc.eeittadminfrontend.controllers

import org.slf4j.{ Logger, LoggerFactory }
import play.api.data.Form
import play.api.data.Forms.{ boolean, default, list, mapping, number, optional, text }
import play.api.i18n.I18nSupport
import play.api.libs.Files.TemporaryFile
import play.api.mvc.{ Action, AnyContent, MessagesControllerComponents, MultipartFormData, Result }
import uk.gov.hmrc.eeittadminfrontend.connectors.GformConnector
import uk.gov.hmrc.eeittadminfrontend.models.sdes.{ DmsMetadataBulkUpdateFormData, DmsMetadataBulkUpdateSession, DmsMetadataBulkUpdateSessionAction, DmsMetadataBulkUpdateSessionCreate, DmsMetadataBulkUpdateStatus, DmsMetadataFileSelection }
import uk.gov.hmrc.eeittadminfrontend.views.html.{ envelope_bulk_update, envelope_bulk_update_progress, envelope_bulk_update_result, envelope_bulk_update_review, envelope_bulk_update_sessions }
import uk.gov.hmrc.internalauth.client.{ FrontendAuthComponents, ~ }
import uk.gov.hmrc.play.bootstrap.controller.WithUrlEncodedAndMultipartFormBinding

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Instant
import javax.inject.Inject
import scala.concurrent.{ ExecutionContext, Future }
import scala.util.Try

class EnvelopeBulkUpdateController @Inject() (
  frontendAuthComponents: FrontendAuthComponents,
  messagesControllerComponents: MessagesControllerComponents,
  gformConnector: GformConnector,
  envelopeBulkUpdateSessions: envelope_bulk_update_sessions,
  envelopeBulkUpdate: envelope_bulk_update,
  envelopeBulkUpdateReview: envelope_bulk_update_review,
  envelopeBulkUpdateProgress: envelope_bulk_update_progress,
  envelopeBulkUpdateResult: envelope_bulk_update_result
)(implicit ec: ExecutionContext)
    extends GformAdminFrontendController(frontendAuthComponents, messagesControllerComponents) with I18nSupport
    with WithUrlEncodedAndMultipartFormBinding {

  private val logger: Logger = LoggerFactory.getLogger(getClass)

  val maxEnvelopeIds = 2000
  val maxSessionsListed = 100
  val maxTicketReferenceLength = 100

  private val formDataMapping = mapping(
    "incorrectFormIds"             -> default(text, ""),
    "incorrectClassificationTypes" -> default(text, ""),
    "correctFormId"                -> default(text, ""),
    "correctClassificationType"    -> default(text, ""),
    "ticketReference"              -> default(text, "")
  )(DmsMetadataBulkUpdateFormData.apply)(DmsMetadataBulkUpdateFormData.unapply)

  private val criteriaForm: Form[DmsMetadataBulkUpdateFormData] = Form(formDataMapping)

  private val fileMapping = mapping(
    "envelopeId"   -> text,
    "fileName"     -> text,
    "subDirectory" -> optional(text),
    "selected"     -> boolean
  )((envelopeId, fileName, subDirectory, selected) =>
    (DmsMetadataFileSelection(envelopeId, fileName, subDirectory), selected)
  ) { case (file, selected) => Some((file.envelopeId, file.fileName, file.subDirectory, selected)) }

  private val reviewForm: Form[(String, Int, List[(DmsMetadataFileSelection, Boolean)])] = Form(
    mapping(
      "action" -> text,
      "page"   -> default(number, 0),
      "files"  -> list(fileMapping)
    )((action, page, files) => (action, page, files))(Some(_))
  )

  private val GoToPage = "page:(\\d+)".r

  def sessions(): Action[AnyContent] =
    authorizedRead.async { implicit request =>
      gformConnector.listBulkUpdateSessions(maxSessionsListed).map {
        case Right(sessions) => Ok(envelopeBulkUpdateSessions(sessions))
        case Left(error)     => InternalServerError(error)
      }
    }

  def newBulkUpdate(): Action[AnyContent] =
    authorizedRead.async { implicit request =>
      Future.successful(Ok(envelopeBulkUpdate(DmsMetadataBulkUpdateFormData(), Map.empty)))
    }

  def preview(): Action[MultipartFormData[TemporaryFile]] =
    authorizedWrite.async(parse.multipartFormData) { implicit request =>
      val formData = criteriaForm.bindFromRequest().fold(_ => DmsMetadataBulkUpdateFormData(), identity)
      val criteria = formData.toCriteria

      val uploadedFile = request.body.file("envelopeIdsFile").filter(_.fileSize > 0)
      val maybeFileContent: Option[String] =
        uploadedFile.flatMap { file =>
          val content = Try(new String(Files.readAllBytes(file.ref.path), StandardCharsets.UTF_8)).toOption
          file.ref.delete()
          content
        }
      val envelopeIds = maybeFileContent.map(DmsMetadataBulkUpdateFormData.parseEnvelopeIds).getOrElse(Nil)
      val ticketReference = formData.ticketReference.trim

      val errors: Map[String, String] = List(
        if (ticketReference.isEmpty) Some("ticketReference" -> "Enter an incident or ticket reference")
        else if (ticketReference.length > maxTicketReferenceLength)
          Some(
            "ticketReference" -> s"Incident or ticket reference must be $maxTicketReferenceLength characters or fewer"
          )
        else None,
        maybeFileContent match {
          case None                           => Some("envelopeIdsFile" -> "Select a CSV file of envelope IDs")
          case Some(_) if envelopeIds.isEmpty => Some("envelopeIdsFile" -> "The file does not contain any envelope IDs")
          case Some(_) if envelopeIds.size > maxEnvelopeIds =>
            Some(
              "envelopeIdsFile" -> s"The file contains ${envelopeIds.size} envelope IDs. You cannot upload more than $maxEnvelopeIds at a time"
            )
          case _ => None
        },
        if (criteria.incorrectFormIds.isEmpty && criteria.incorrectClassificationTypes.isEmpty)
          Some("incorrectFormIds" -> "Enter at least one incorrect form ID or incorrect classification type")
        else None,
        if (criteria.correctFormId.isEmpty && criteria.correctClassificationType.isEmpty)
          Some("correctFormId" -> "Enter a correct form ID and/or a correct classification type")
        else None
      ).flatten.toMap

      if (errors.nonEmpty) {
        Future.successful(BadRequest(envelopeBulkUpdate(formData, errors)))
      } else {
        val username = request.retrieval.value
        gformConnector
          .createBulkUpdateSession(
            DmsMetadataBulkUpdateSessionCreate(
              username,
              uploadedFile.map(_.filename),
              ticketReference,
              criteria,
              envelopeIds
            )
          )
          .map {
            case Right(sessionId) =>
              logger.info(
                s"User '$username' created DMS metadata bulk update session '$sessionId' for ${envelopeIds.size} envelopes (incident or ticket reference: $ticketReference)"
              )
              Redirect(routes.EnvelopeBulkUpdateController.session(sessionId))
            case Left(error) => InternalServerError(error)
          }
      }
    }

  def session(sessionId: String, page: Int): Action[AnyContent] =
    authorizedReadWithDataAccessCheck.async { implicit request =>
      val _ ~ canSubmit = request.retrieval
      gformConnector.getBulkUpdateSession(sessionId).map {
        case Left(error) => InternalServerError(error)
        case Right(None) => Redirect(routes.EnvelopeBulkUpdateController.sessions())
        case Right(Some(session)) =>
          val stalled = session.isStalled(Instant.now)
          session.status match {
            case DmsMetadataBulkUpdateStatus.InReview =>
              Ok(
                envelopeBulkUpdateReview(session, Math.min(Math.max(page, 0), session.reviewPageCount - 1), canSubmit)
              )
            case DmsMetadataBulkUpdateStatus.Checking => Ok(envelopeBulkUpdateProgress(session, stalled))
            case _                                    => Ok(envelopeBulkUpdateResult(session, stalled, canSubmit))
          }
      }
    }

  def update(sessionId: String): Action[AnyContent] =
    authorizedWrite.async { implicit request =>
      handleAction(sessionId, request.retrieval.value, canSubmit = false)
    }

  /** Updating the metadata and resending the envelopes (or resuming a part-finished submission) requires data access */
  def submit(sessionId: String): Action[AnyContent] =
    authorizedDataAccess.async { implicit request =>
      handleAction(sessionId, request.retrieval.value, canSubmit = true)
    }

  private def handleAction(sessionId: String, username: String, canSubmit: Boolean)(implicit
    request: play.api.mvc.Request[AnyContent]
  ): Future[Result] = {
    val backToSession = Redirect(routes.EnvelopeBulkUpdateController.session(sessionId))
    val backToSessions = Redirect(routes.EnvelopeBulkUpdateController.sessions())

    // If gform rejects the action because the session has moved on (e.g. already submitted), the session page shows
    // its current state
    def sessionAction(action: String, selectedFiles: List[DmsMetadataFileSelection], onSuccess: Result) =
      gformConnector
        .bulkUpdateSessionAction(sessionId, action, DmsMetadataBulkUpdateSessionAction(username, selectedFiles))
        .map {
          case Right(true)  => onSuccess
          case Right(false) => backToSession
          case Left(error)  => InternalServerError(error)
        }

    reviewForm
      .bindFromRequest()
      .fold(
        _ => Future.successful(backToSession),
        { case (action, page, files) =>
          gformConnector.getBulkUpdateSession(sessionId).flatMap {
            case Left(error)          => Future.successful(InternalServerError(error))
            case Right(None)          => Future.successful(backToSessions)
            case Right(Some(session)) =>
              // Only the files on the posted page are submitted, so merge them into the selection for the other pages
              val selectedFiles = session.mergeSelection(files)
              def saveAndShow(selection: List[DmsMetadataFileSelection], page: Int) =
                sessionAction(
                  "selection",
                  selection,
                  Redirect(routes.EnvelopeBulkUpdateController.session(sessionId, page).withFragment("review-list"))
                )
              action match {
                case GoToPage(target) => saveAndShow(selectedFiles, target.toInt)
                case "select-all"     => saveAndShow(session.allFiles, page)
                case "select-matched" => saveAndShow(DmsMetadataBulkUpdateSession.matchedFiles(session.matches), page)
                case "select-none"    => saveAndShow(Nil, page)
                case "save"           => sessionAction("selection", selectedFiles, backToSessions)
                case "refresh"        => sessionAction("check", selectedFiles, backToSession)
                case "cancel"         => sessionAction("cancel", Nil, backToSessions)
                case "confirm" if canSubmit && selectedFiles.nonEmpty =>
                  logSubmission(sessionId, session, selectedFiles, username)
                  sessionAction("submit", selectedFiles, backToSession)
                case "confirm" => saveAndShow(selectedFiles, page)
                // Resuming a check is harmless, but resuming a submission updates and resends envelopes
                case "resume" if canSubmit || session.status == DmsMetadataBulkUpdateStatus.Checking =>
                  sessionAction("resume", Nil, backToSession)
                case _ => Future.successful(backToSession)
              }
          }
        }
      )
  }

  def delete(sessionId: String): Action[AnyContent] =
    authorizedWrite.async { implicit request =>
      val username = request.retrieval.value
      gformConnector.deleteBulkUpdateSession(sessionId, username).map {
        case Left(error) => InternalServerError(error)
        case Right(deleted) =>
          if (deleted) logger.info(s"User '$username' deleted cancelled DMS metadata bulk update session '$sessionId'")
          Redirect(routes.EnvelopeBulkUpdateController.sessions())
      }
    }

  private def logSubmission(
    sessionId: String,
    session: DmsMetadataBulkUpdateSession,
    selectedFiles: List[DmsMetadataFileSelection],
    username: String
  ): Unit = {
    val bulkRequest = session.criteria
    logger.info(
      s"User '$username' confirmed DMS metadata bulk update session '$sessionId' (incident or ticket reference: ${session.ticketReference}) for ${selectedFiles.size} metadata files in ${selectedFiles
        .map(_.envelopeId)
        .distinct
        .size} envelopes (incorrect form_ids: ${bulkRequest.incorrectFormIds.mkString(", ")}, incorrect classification_types: ${bulkRequest.incorrectClassificationTypes
        .mkString(", ")}, new form_id: ${bulkRequest.correctFormId.getOrElse("unchanged")}, new classification_type: ${bulkRequest.correctClassificationType
        .getOrElse("unchanged")})"
    )
  }
}
