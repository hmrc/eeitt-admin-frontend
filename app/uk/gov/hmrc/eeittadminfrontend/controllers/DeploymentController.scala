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

package uk.gov.hmrc.eeittadminfrontend.controllers

import cats._
import cats.data.Validated.{ Invalid, Valid }
import cats.data.{ EitherT, NonEmptyList, Validated }
import cats.effect.IO
import cats.syntax.all._
import io.circe.syntax._
import io.circe.{ JsonObject, Json => CJson }
import org.slf4j.{ Logger, LoggerFactory }
import play.api.i18n.I18nSupport
import play.api.libs.json.Json
import play.api.mvc._
import play.twirl.api.{ Html, HtmlFormat }
import uk.gov.hmrc.eeittadminfrontend.deployment.GithubPath.asPath
import uk.gov.hmrc.eeittadminfrontend.deployment._
import uk.gov.hmrc.eeittadminfrontend.diff.{ DiffConfig, DiffMaker }
import uk.gov.hmrc.eeittadminfrontend.history.DateFilter.{ DateOnly, DateTime }
import uk.gov.hmrc.eeittadminfrontend.history.{ DateFilter, HistoryFilter }
import uk.gov.hmrc.eeittadminfrontend.models.github.{ Authorization, LastCommitCheck, PrettyPrintJson, TemplateSnapshot }
import uk.gov.hmrc.eeittadminfrontend.models.{ CircePlayHelpers, FormTemplateId, Username }
import uk.gov.hmrc.eeittadminfrontend.services._
import uk.gov.hmrc.eeittadminfrontend.utils.DateUtils
import uk.gov.hmrc.eeittadminfrontend.validators.DateValidator.validateDateFilter
import uk.gov.hmrc.eeittadminfrontend.validators.FormTemplateValidator
import uk.gov.hmrc.eeittadminfrontend.views.components.DateTime.dateTimeComponent
import uk.gov.hmrc.govukfrontend.views.html.components._
import uk.gov.hmrc.internalauth.client.FrontendAuthComponents
import uk.gov.hmrc.play.bootstrap.binders.RedirectUrl.idFunctor
import uk.gov.hmrc.play.bootstrap.binders.{ OnlyRelative, RedirectUrl }

import java.time.Instant
import javax.inject.Inject
import scala.concurrent.{ ExecutionContext, Future }

class DeploymentController @Inject() (
  authorization: Authorization,
  frontendAuthComponents: FrontendAuthComponents,
  gformService: GformService,
  githubService: GithubService,
  deploymentService: DeploymentService,
  cachingService: CachingService,
  formTemplateValidator: FormTemplateValidator,
  messagesControllerComponents: MessagesControllerComponents,
  deployment_new: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_new,
  deployment_existing: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_existing,
  deployment_confirm_no_version_change: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_confirm_no_version_change,
  deployment_confirm_allow_old_version_journey: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_confirm_allow_old_version_journey,
  deploymentsView: uk.gov.hmrc.eeittadminfrontend.views.html.deployments,
  deployment_home: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_home,
  deployment_deleted: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_deleted,
  deployment_history: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_history,
  deployment_success: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_success,
  handlebars_template: uk.gov.hmrc.eeittadminfrontend.views.html.handlebars_template,
  deployment_history_overview: uk.gov.hmrc.eeittadminfrontend.views.html.deployment_history_overview,
  diffConfig: DiffConfig
)(implicit ec: ExecutionContext)
    extends GformAdminFrontendController(frontendAuthComponents, messagesControllerComponents) with I18nSupport {

  private val logger: Logger = LoggerFactory.getLogger(getClass)

  private val ioToFuture: IO ~> Future = new (IO ~> Future) {
    def apply[A](fa: IO[A]): Future[A] = fa.unsafeToFuture()
  }

  def download(formTemplateId: FormTemplateId) = authorizedRead.async { implicit request =>
    EitherT(gformService.getFormTemplate(formTemplateId)).fold(
      error => Ok(s"Problem when fetching form template: $formTemplateId. Reason: $error"),
      mongoContent => Ok(PrettyPrintJson.asString(mongoContent.content.jsonContent))
    )
  }

  def downloadHandlebarsTemplate(formTemplateId: FormTemplateId) = authorizedRead.async { implicit request =>
    EitherT(gformService.getHandlebarsTemplate(formTemplateId)).fold(
      error => Ok(s"Problem when fetching handlebars template: ${formTemplateId.value}. Reason: $error"),
      mongoContent => Ok(handlebars_template(formTemplateId, Html(mongoContent.content.textContent)))
    )
  }

  def downloadHandlebarsSchema(formTemplateId: FormTemplateId) = authorizedRead.async { implicit request =>
    EitherT(gformService.getHandlebarsSchema(formTemplateId)).fold(
      error => Ok(s"Problem when fetching handlebars schema: ${formTemplateId.value}. Reason: $error"),
      mongoContent => Ok(PrettyPrintJson.asString(mongoContent.content.jsonContent))
    )
  }

  private def mkDeploymentDiff(deploymentRecords: List[DeploymentRecord]): NonEmptyList[DeploymentDiff] = {
    val deploymentDiffsDouble: List[DeploymentDiff.Double] = deploymentRecords
      .sliding(2)
      .toList
      .collect { case sha1 :: sha2 :: Nil => DeploymentDiff.Double(sha2, sha1) }

    val lastDeploymentDiff =
      deploymentRecords.lastOption.fold[DeploymentDiff](DeploymentDiff.None)(lastDeploymentDiff =>
        DeploymentDiff.Single(lastDeploymentDiff)
      )
    (NonEmptyList.one(lastDeploymentDiff) ++ deploymentDiffsDouble.reverse).reverse
  }

  private def compareDeploymentDiff(
    formTemplateId: FormTemplateId,
    sha1: BlobSha,
    sha2: BlobSha
  ): EitherT[IO, String, Html] = {
    val fileName = Filename(formTemplateId.value)
    for {
      blob1 <- githubService.getBlob(fileName, sha1)
      blob2 <- githubService.getBlob(fileName, sha2)
    } yield {
      val diff = DiffMaker.getDiff(
        sha1.value,
        sha2.value,
        blob1,
        blob2,
        diffConfig.timeout
      )
      uk.gov.hmrc.eeittadminfrontend.views.html.deployment_diff(Html(diff))
    }
  }

  def history1(formTemplateId: FormTemplateId) = authorizedRead.async { implicit request =>
    deploymentService.find(formTemplateId).flatMap { deploymentRecords =>
      val deploymentDiffs = mkDeploymentDiff(deploymentRecords)
      val (sha1, sha2) = deploymentDiffs.head.toSha
      hist(formTemplateId, deploymentDiffs, sha1, sha2)
    }
  }

  def history(formTemplateId: FormTemplateId, sha1: BlobSha, sha2: BlobSha) = authorizedRead.async { implicit request =>
    deploymentService.find(formTemplateId).flatMap { deploymentRecords =>
      val deploymentDiffs = mkDeploymentDiff(deploymentRecords)
      deploymentDiffs.map(_.toTableRow(authorization, sha1, sha2))
      hist(formTemplateId, deploymentDiffs, sha1, sha2)
    }
  }

  def hist(formTemplateId: FormTemplateId, deploymentDiffs: NonEmptyList[DeploymentDiff], sha1: BlobSha, sha2: BlobSha)(
    implicit request: Request[AnyContent]
  ): Future[Result] = {

    val noDiff = EitherT.rightT[IO, String](HtmlFormat.empty)

    val diff = deploymentDiffs.head
      .fold(_ => noDiff)(_ => noDiff) { _ =>
        compareDeploymentDiff(formTemplateId, sha1, sha2)
      }

    diff
      .map { diffHtmlData =>
        val diffData = deploymentDiffs.map(_.toTableRow(authorization, sha1, sha2))
        val table: Table = historyTable(diffData)
        Ok(deployment_history(formTemplateId, table, diffHtmlData))
      }
      .mapK(ioToFuture)
      .fold(error => BadRequest(error), identity)
  }

  def cutNewVersion(formTemplateId: FormTemplateId, filename: Filename, commit: CommitSha, sha: BlobSha) =
    authorizedWrite.async { implicit request =>
      withReviewedContent(filename, commit, sha) { githubContent =>
        if (githubContent.path != GithubPath.RootPath || githubContent.deploymentId != formTemplateId)
          EitherT.leftT("The reviewed template does not match the requested form.")
        else {
          val githubJson: CJson = githubContent.content.jsonContent
          for {
            mongoContent <- EitherT(gformService.getFormTemplate(formTemplateId))
            mongoJson = mongoContent.content.jsonContent
            mongoVersion <- EitherT.fromEither[Future](getTemplateVersion(mongoJson))
            versionedTemplateId = formTemplateId.value + "-v" + mongoVersion
            mongoIdUpdated <- EitherT.fromEither[Future](
                                mongoJson.hcursor
                                  .downField("_id")
                                  .withFocus(_.mapString(_ => versionedTemplateId))
                                  .up
                                  .focus
                                  .toRight(s"Cannot find '_id' field in mongo json $mongoJson")
                              )
            updatedMongoJson = CJson.obj("accessibilityUrl" := formTemplateId.value).deepMerge(mongoIdUpdated)
            updatedGithubJson <- EitherT.fromEither[Future] {
                                   githubJson.asObject
                                     .map { jsonObject =>
                                       val updatedFields = jsonObject.toList.flatMap {
                                         case id @ ("_id", value) =>
                                           List(
                                             id,
                                             "legacyFormIds" -> CJson.arr(versionedTemplateId.asJson)
                                           )
                                         case ("legacyFormIds", _) => Nil // Remove existing legacyFormIds
                                         case keep                 => List(keep)
                                       }
                                       CJson.fromJsonObject(JsonObject.fromIterable(updatedFields))
                                     }
                                     .toRight(s"Github json error. Expected json object, but got: $githubJson")
                                 }
            updatedGithubContent =
              githubContent.copy(content = ContentValue.JsonContent(updatedGithubJson))
            _ <- getHandlebarsPayloadIds(mongoJson).traverse { handlebarId =>
                   val handlebarTemplateId = FormTemplateId(s"${formTemplateId.value}-$handlebarId")
                   val versionedHandlebarTemplateId =
                     FormTemplateId(s"${formTemplateId.value}-v$mongoVersion-$handlebarId")
                   for {
                     rawHandlebarsTemplate <- EitherT(gformService.getRawHandlebarsTemplate(handlebarTemplateId))
                     _ <- if (rawHandlebarsTemplate.content.textContent.nonEmpty)
                            gformService.saveHandlebarsTemplate(
                              versionedHandlebarTemplateId,
                              rawHandlebarsTemplate.content.textContent
                            )
                          else EitherT.rightT[Future, String](())
                   } yield ()
                 }
            _ <- getHandlebarsSchemaIds(mongoJson).traverse { handlebarSchemaId =>
                   val versionedHandlebarSchemaId = FormTemplateId(s"${formTemplateId.value}-v$mongoVersion")
                   for {
                     handlebarsSchema <- EitherT(gformService.getHandlebarsSchema(formTemplateId))
                     _ <- if (!handlebarsSchema.content.jsonContent.isNull)
                            gformService.saveHandlebarsSchema(
                              versionedHandlebarSchemaId,
                              CircePlayHelpers.circeToPlayUnsafe(handlebarsSchema.content.jsonContent)
                            )
                          else EitherT.rightT[Future, String](())
                   } yield ()
                 }
            _      <- gformService.saveTemplate(FormTemplateId(versionedTemplateId), updatedMongoJson)
            result <- deployGithubContent(Username.fromRetrieval(request.retrieval), filename, updatedGithubContent)
          } yield result
        }
      }
    }

  private def deployGithubContent(username: Username, filename: Filename, githubContent: GithubContent)(implicit
    request: Request[_]
  ): EitherT[Future, String, Result] = {
    logDeploymentStatus(username, filename, "started")

    val deploymentRecord = DeploymentRecord(
      username = username,
      createdAt = Instant.now(),
      filename = filename,
      formTemplateId = githubContent.formTemplateId,
      blobSha = githubContent.blobSha,
      commitSha = githubContent.commitSha
    )

    val saveResult: EitherT[Future, String, Option[String]] = githubContent.path match {
      case GithubPath.RootPath =>
        gformService.saveTemplate(githubContent.formTemplateId, githubContent.content.jsonContent)
      case GithubPath.HandlebarsPath =>
        gformService.saveHandlebarsTemplate(githubContent.formTemplateId, githubContent.content.textContent)
      case GithubPath.HandlebarsSchemaPath =>
        gformService.saveHandlebarsSchema(
          githubContent.formTemplateId,
          CircePlayHelpers.circeToPlayUnsafe(githubContent.content.jsonContent)
        )
    }

    val saveDeployment =
      saveResult.flatTap(_ => EitherT.rightT[Future, String](deploymentService.save(deploymentRecord)))

    saveDeployment.bimap(
      error => {
        logDeploymentStatus(username, filename, s"failed with: $error")
        error
      },
      maybeWarning => {
        val formTemplateId = githubContent.formTemplateId
        logDeploymentStatus(username, filename, formTemplateId.value + " successfully deployed")
        Ok(deployment_success(formTemplateId, filename, maybeWarning))
      }
    )
  }
  private def logDeploymentStatus(username: Username, filename: Filename, message: String): Unit =
    logger.info(s"$username deployment of filename ${filename.value} " + message)

  def deployFilename(filename: Filename, commit: CommitSha, sha: BlobSha) = authorizedWrite.async { implicit request =>
    withReviewedContent(filename, commit, sha) { githubContent =>
      deployGithubContent(Username.fromRetrieval(request.retrieval), filename, githubContent)
    }
  }

  private def getTemplateVersion(json: CJson): Either[String, Int] =
    json.hcursor
      .downField("version")
      .as[Int]
      .leftMap(_.getMessage)

  private def getHandlebarsPayloadIds(json: CJson): List[String] =
    json.hcursor
      .downField("destinations")
      .focus
      .flatMap { focus =>
        focus.asArray.map { arr =>
          arr.flatMap { obj =>
            val cursor = obj.hcursor
            for {
              id <- cursor.downField("id").as[String].toOption
              handlebarPayload <- cursor
                                    .downField("handlebarPayload")
                                    .as[Boolean]
                                    .toOption
                                    .orElse(Some(false))
              destinationType  <- cursor.downField("type").as[String].toOption
              dataOutputFormat <- cursor.downField("dataOutputFormat").as[String].toOption.orElse(Some(""))
              if destinationType === "handlebarsHttpApi" || handlebarPayload || dataOutputFormat === "hbs"
            } yield id
          }
        }
      }
      .map(_.toList)
      .getOrElse(Nil)

  private def getHandlebarsSchemaIds(json: CJson): List[String] =
    json.hcursor
      .downField("destinations")
      .focus
      .flatMap { focus =>
        focus.asArray.map { arr =>
          arr.flatMap { obj =>
            val cursor = obj.hcursor
            for {
              id <- cursor.downField("id").as[String].toOption
              validateHandlebarPayload <- cursor
                                            .downField("validateHandlebarPayload")
                                            .as[Boolean]
                                            .toOption
                                            .orElse(Some(false))
              if validateHandlebarPayload
            } yield id
          }
        }
      }
      .map(_.toList)
      .getOrElse(Nil)

  def deploymentExisting(
    formTemplateId: FormTemplateId,
    filename: Filename
  ) =
    authorizedWrite.async { implicit request =>
      withLastCommit { (lastCommitCheck, snapshot) =>
        withGithubContentFromSnapshot(snapshot, filename) { githubContent =>
          val reviewedCommit = CommitSha(snapshot.commit.sha)
          val mongoContent = githubContent.path match {
            case GithubPath.RootPath             => gformService.getFormTemplate(formTemplateId)
            case GithubPath.HandlebarsPath       => gformService.getRawHandlebarsTemplate(formTemplateId)
            case GithubPath.HandlebarsSchemaPath => gformService.getHandlebarsSchema(formTemplateId)
          }

          val downloadAction = githubContent.path match {
            case GithubPath.RootPath =>
              routes.DeploymentController.download(formTemplateId)
            case GithubPath.HandlebarsPath =>
              routes.DeploymentController.downloadHandlebarsTemplate(formTemplateId)
            case GithubPath.HandlebarsSchemaPath =>
              routes.DeploymentController.downloadHandlebarsSchema(formTemplateId)
          }
          val downloadLink =
            uk.gov.hmrc.eeittadminfrontend.views.html.deployment_link_download_gform(formTemplateId, downloadAction)
          (
            EitherT(mongoContent),
            githubService.getCommit(githubContent.commitSha).mapK(ioToFuture),
            EitherT.right[String](deploymentService.find(githubContent.formTemplateId)),
            EitherT.liftF[Future, String, Either[String, Unit]](
              formTemplateValidator.validate(githubContent.content.jsonContent)
            ),
            EitherT(
              gformService
                .retrieveContentsForHandlebars(formTemplateId, snapshot.contents.toList, githubContent.path)
            )
          ).parMapN {
            case (
                  mongoTemplate,
                  commit,
                  deploymentRecords,
                  validationResult,
                  (mongoTemplateHandlebars, githubContentHandlebars)
                ) =>
              val formActionOrError: Either[Call, String] = if (githubContent.path === GithubPath.RootPath) {
                val maybeMongoVersion: Option[Int] = getTemplateVersion(mongoTemplate.content.jsonContent).toOption

                val maybeGithubVersion: Option[Int] = getTemplateVersion(githubContent.content.jsonContent).toOption

                (maybeMongoVersion, maybeGithubVersion) match {
                  case (Some(mongoVersion), Some(githubVersion)) if mongoVersion === githubVersion =>
                    Left(
                      uk.gov.hmrc.eeittadminfrontend.controllers.routes.DeploymentController
                        .confirmNoVersionChange(formTemplateId, filename, reviewedCommit, githubContent.blobSha)
                    )
                  case (Some(mongoVersion), Some(githubVersion)) if mongoVersion + 1 === githubVersion =>
                    Left(
                      uk.gov.hmrc.eeittadminfrontend.controllers.routes.DeploymentController
                        .confirmAllowOldVersionJourney(formTemplateId, filename, reviewedCommit, githubContent.blobSha)
                    )
                  case (Some(mongoVersion), githubVersion) =>
                    val githubVersionDescription =
                      githubVersion.fold("missing in the json template")(version => s"$version instead")
                    Right(
                      s"Github versions needs to be $mongoVersion or ${mongoVersion + 1}. But it is $githubVersionDescription. Deployment is disabled until this mismatch is resolved."
                    )

                  case (None, _) =>
                    Right("Mongo template needs to have a version")
                }
              } else {
                Left(routes.DeploymentController.deployFilename(filename, reviewedCommit, githubContent.blobSha))
              }

              val validationWarning: Option[String] = validationResult.swap.toOption
              val diff = DiffMaker.getDiff(filename, mongoTemplate, githubContent, diffConfig.timeout)
              val inSync = DiffMaker.inSync(mongoTemplate, githubContent)
              val diffHtml = uk.gov.hmrc.eeittadminfrontend.views.html.deployment_diff(Html(diff))
              val reconciliationLookup: ReconciliationLookup =
                toReconciliationLookup(mongoTemplateHandlebars, githubContentHandlebars)

              Ok(
                deployment_existing(
                  formTemplateId,
                  diffHtml,
                  commit,
                  githubContent,
                  filename,
                  reviewedCommit,
                  inSync,
                  deploymentRecords.headOption,
                  lastCommitCheck,
                  authorization,
                  validationWarning,
                  downloadLink,
                  existingTemplatesTable(reconciliationLookup.existingTemplates),
                  reconciliationLookup,
                  formActionOrError
                )
              )
          }
        }
      }
    }

  def confirmNoVersionChange(formTemplateId: FormTemplateId, filename: Filename, commit: CommitSha, sha: BlobSha) =
    authorizedWrite.async { implicit request =>
      Ok(deployment_confirm_no_version_change(formTemplateId, filename, commit, sha)).pure[Future]
    }

  def confirmAllowOldVersionJourney(
    formTemplateId: FormTemplateId,
    filename: Filename,
    commit: CommitSha,
    sha: BlobSha
  ) =
    authorizedWrite.async { implicit request =>
      Ok(deployment_confirm_allow_old_version_journey(formTemplateId, filename, commit, sha)).pure[Future]
    }

  def delete(formTemplateId: FormTemplateId) =
    authorizedDelete.async { implicit request =>
      val username = request.retrieval.value
      logger.info(s"$username is deleting ${formTemplateId.value}")
      gformService.deleteTemplate(formTemplateId).map { deleteResults =>
        logger.info(s"$username deleted ${formTemplateId.value}: $deleteResults")
        Ok(Json.toJson(deleteResults))
      }
    }

  def deleteHandlebarsTemplate(formTemplateId: FormTemplateId) =
    authorizedDelete.async { implicit request =>
      val username = request.retrieval.value
      logger.info(s"$username is deleting ${formTemplateId.value}")
      gformService.deleteHandlebarsTemplate(formTemplateId).map { deleteResult =>
        logger.info(s"$username deleted ${formTemplateId.value}: $deleteResult")
        Ok(Json.toJson(deleteResult))
      }
    }

  def deleteHandlebarsSchema(formTemplateId: FormTemplateId) =
    authorizedDelete.async { implicit request =>
      val username = request.retrieval.value
      logger.info(s"$username is deleting ${formTemplateId.value}")
      gformService.deleteHandlebarsSchema(formTemplateId).map { deleteResult =>
        logger.info(s"$username deleted ${formTemplateId.value}: $deleteResult")
        Ok(Json.toJson(deleteResult))
      }
    }

  def deploymentDeleted(formTemplateId: FormTemplateId, githubPath: GithubPath) = authorizedDelete.async {
    implicit request =>
      val downloadLink = githubPath match {
        case GithubPath.RootPath =>
          uk.gov.hmrc.eeittadminfrontend.views.html
            .deployment_link_download_gform(formTemplateId, routes.DeploymentController.download(formTemplateId))
        case GithubPath.HandlebarsPath =>
          uk.gov.hmrc.eeittadminfrontend.views.html
            .deployment_link_download_gform(
              formTemplateId,
              routes.DeploymentController.downloadHandlebarsTemplate(formTemplateId)
            )
        case GithubPath.HandlebarsSchemaPath =>
          uk.gov.hmrc.eeittadminfrontend.views.html
            .deployment_link_download_gform(
              formTemplateId,
              routes.DeploymentController.downloadHandlebarsSchema(formTemplateId)
            )
      }

      val deleteAction = githubPath match {
        case GithubPath.RootPath =>
          uk.gov.hmrc.eeittadminfrontend.controllers.routes.DeploymentController.delete(formTemplateId)
        case GithubPath.HandlebarsPath =>
          uk.gov.hmrc.eeittadminfrontend.controllers.routes.DeploymentController
            .deleteHandlebarsTemplate(formTemplateId)
        case GithubPath.HandlebarsSchemaPath =>
          uk.gov.hmrc.eeittadminfrontend.controllers.routes.DeploymentController.deleteHandlebarsSchema(formTemplateId)
      }
      Ok(deployment_deleted(formTemplateId, downloadLink, deleteAction)).pure[Future]
  }

  def deploymentNew(
    formTemplateId: FormTemplateId,
    filename: Filename,
    sha: BlobSha
  ) =
    authorizedWrite.async { implicit request =>
      withLastCommit { (lastCommitCheck, snapshot) =>
        withGithubContentFromSnapshot(snapshot, filename) { githubContent =>
          (
            githubService.getCommit(githubContent.commitSha).mapK(ioToFuture),
            EitherT.liftF[Future, String, Either[String, Unit]](
              formTemplateValidator.validate(githubContent.content.jsonContent)
            )
          ).parMapN { case (commit, validationResult) =>
            val validationWarning: Option[String] = validationResult.swap.toOption
            Ok(
              deployment_new(
                formTemplateId,
                commit,
                githubContent,
                filename,
                CommitSha(snapshot.commit.sha),
                lastCommitCheck,
                authorization,
                validationWarning
              )
            )
          }
        }
      }
    }

  private def withGithubContentFromSnapshot(
    snapshot: TemplateSnapshot,
    filename: Filename
  )(f: GithubContent => EitherT[Future, String, Result]): EitherT[Future, String, Result] =
    snapshot.contents
      .get(filename)
      .fold(EitherT.leftT[Future, Result](s"No ${filename.value} found in the cache")) { githubContent =>
        f(githubContent)
      }

  private def withReviewedContent(filename: Filename, commit: CommitSha, sha: BlobSha)(
    f: GithubContent => EitherT[Future, String, Result]
  ): Future[Result] =
    cachingService.reviewedContent(filename, commit, sha).flatMap {
      case Right(content) => f(content).fold(error => BadRequest(error), identity)
      case Left(error)    => Future.successful(Conflict(error))
    }

  def refreshCache(redirectUrl: RedirectUrl) = authorizedRead.async { request =>
    cachingService.refreshCache()
    Redirect(redirectUrl.get(OnlyRelative).url).pure[Future]
  }

  def resetCache(redirectUrl: RedirectUrl) = authorizedWrite.async { _ =>
    cachingService.resetCache().map {
      case CachingService.ResetResult.Cleared | CachingService.ResetResult.Failed =>
        Redirect(redirectUrl.get(OnlyRelative).url)
      case CachingService.ResetResult.Busy =>
        Conflict("Wait for the current template cache operation to finish before clearing the cache.")
    }
  }

  def deploymentHome = authorizedRead.async { implicit request =>
    cachingService.cacheStatus.map { status =>
      val page = deployment_home(authorization, status)
      if (status == CacheStatus.Unavailable) ServiceUnavailable(page) else Ok(page)
    }
  }

  private def withLastCommit(
    f: (LastCommitCheck, TemplateSnapshot) => EitherT[Future, String, Result]
  ): Future[Result] =
    cachingService.readySnapshot.transformWith {
      case scala.util.Success(Some(snapshot)) =>
        val result =
          EitherT.fromEither[Future](snapshot.deploymentConflict.toLeft(())).flatMap { _ =>
            githubService.lastCommit
              .mapK(ioToFuture)
              .flatMap { lastCommit =>
                f(LastCommitCheck(CacheStatus.Refreshed(snapshot.commit), lastCommit), snapshot)
              }
          }

        result.fold(error => BadRequest(error), identity)
      case scala.util.Success(None) =>
        Future.successful(BadRequest("Cache of Github templates needs refreshing"))
      case scala.util.Failure(error) =>
        logger.error("Could not load the shared GitHub template cache", error)
        Future.successful(ServiceUnavailable("Could not load the GitHub template cache. Try again."))
    }

  def deployments =
    authorizedRead.async { implicit request =>
      val username = request.retrieval.value
      withLastCommit { (lastCommitCheck, snapshot) =>
        for {
          mongoTemplateIds <- EitherT(gformService.getAllGformsTemplates)
          mongoHandlebarsIds <- {
            logger.info(s"$username Loading ${mongoTemplateIds.size} templates from MongoDB")
            EitherT(gformService.getAllHandlebarsTemplates)
          }
          mongoHandlebarsSchemaIds <- {
            logger.info(s"$username Loading ${mongoHandlebarsIds.size} handlebar templates from MongoDB")
            EitherT(gformService.getAllHandlebarsSchemas)
          }
          mongoContentsForTemplate <- {
            logger.info(s"$username Loading ${mongoHandlebarsSchemaIds.size} handlebar schemas from MongoDB")
            mongoTemplateIds.parTraverse(formTemplateId => EitherT(gformService.getFormTemplate(formTemplateId)))
          }
          mongoContentsForHandlebars <-
            mongoHandlebarsIds.parTraverse(id => EitherT(gformService.getRawHandlebarsTemplate(id)))
          mongoContentsForHandlebarsSchema <-
            mongoHandlebarsSchemaIds.parTraverse(id => EitherT(gformService.getHandlebarsSchema(id)))
          mongoTemplates = mongoContentsForTemplate ++ mongoContentsForHandlebars ++ mongoContentsForHandlebarsSchema
          reconciliationLookup = toReconciliationLookup(mongoTemplates, snapshot.contents.toList)
        } yield Ok(
          deploymentsView(
            reconciliationLookup,
            existingTemplatesTable(reconciliationLookup.existingTemplates),
            newTemplatesTable(reconciliationLookup.newTemplates),
            lastCommitCheck,
            authorization
          )
        )
      }
    }

  private def toReconciliationLookup(
    mongoTemplates: List[MongoContent],
    githubTemplates: List[(Filename, GithubContent)]
  ): ReconciliationLookup = {

    val mongoLookup: Map[FullPath, MongoContent] =
      mongoTemplates.map(a => a.fullPath -> a).toMap

    val reconciliations: List[Reconciliation] = githubTemplates.map { case (filename, githubContent) =>
      reconciliation(
        mongoLookup,
        githubContent,
        filename
      )
    }

    val n: List[Reconciliation.New] = reconciliations.collect { case r: Reconciliation.New => r }
    val e: List[Reconciliation.Existing] = reconciliations.collect { case r: Reconciliation.Existing => r }

    val allGithubFullPaths = githubTemplates.iterator.map { case (_, content) => content.fullPath }.toSet
    val deletedTemplates: List[Reconciliation.Deleted] =
      mongoLookup.keys.toList
        .filterNot(allGithubFullPaths.contains)
        .sortBy(_.value)
        .map(fullPath =>
          mongoLookup.get(fullPath).map(_.path) match {
            case Some(GithubPath.RootPath) =>
              val formTemplateId = FormTemplateId(fullPath.value)
              Reconciliation
                .Deleted(
                  formTemplateId,
                  GithubPath.RootPath,
                  routes.DeploymentController.deploymentDeleted(formTemplateId, GithubPath.RootPath)
                )
            case Some(GithubPath.HandlebarsPath) =>
              val formTemplateId = FormTemplateId(fullPath.value.replaceFirst(asPath(GithubPath.HandlebarsPath), ""))
              Reconciliation
                .Deleted(
                  formTemplateId,
                  GithubPath.HandlebarsPath,
                  routes.DeploymentController.deploymentDeleted(formTemplateId, GithubPath.HandlebarsPath)
                )
            case Some(GithubPath.HandlebarsSchemaPath) =>
              val formTemplateId = FormTemplateId(fullPath.value.replaceFirst(asPath(GithubPath.HandlebarsPath), ""))
              Reconciliation
                .Deleted(
                  formTemplateId,
                  GithubPath.HandlebarsSchemaPath,
                  routes.DeploymentController.deploymentDeleted(formTemplateId, GithubPath.HandlebarsSchemaPath)
                )
            case None => throw new RuntimeException(s"Content not found for form template: ${fullPath.value}")
          }
        )
    ReconciliationLookup(n.groupBy(_.formTemplateId), e.groupBy(_.formTemplateId), deletedTemplates)
  }

  private def reconciliation(
    mongoLookup: Map[FullPath, MongoContent],
    githubContent: GithubContent,
    filename: Filename
  ): Reconciliation = {
    val formTemplateId = githubContent.deploymentId
    val fullPath = githubContent.fullPath
    mongoLookup.get(fullPath) match {
      case None =>
        Reconciliation.New(
          formTemplateId,
          githubContent.path,
          filename,
          routes.DeploymentController.deploymentNew(
            formTemplateId,
            filename,
            githubContent.blobSha
          )
        )
      case Some(mongoContent) =>
        if (mongoContent.path === githubContent.path) {
          val inSync = DiffMaker.inSync(mongoContent, githubContent)
          Reconciliation.Existing(
            formTemplateId,
            githubContent.path,
            filename,
            routes.DeploymentController
              .deploymentExisting(formTemplateId, filename),
            inSync
          )
        } else {
          Reconciliation.New(
            formTemplateId,
            githubContent.path,
            filename,
            routes.DeploymentController.deploymentNew(
              formTemplateId,
              filename,
              githubContent.blobSha
            )
          )
        }
    }
  }

  private def existingTemplatesTable(existing: Map[FormTemplateId, List[Reconciliation.Existing]]): Table =
    Table(
      rows =
        for {
          (_, reconciliations) <- existing.toList.sortBy(_._1.value)
          reconciliation       <- reconciliations
        } yield Seq(
          TableRow(
            content = HtmlContent(uk.gov.hmrc.eeittadminfrontend.views.html.deployment_link(reconciliation))
          ),
          TableRow(
            content = Text(reconciliation.filename.value)
          ),
          TableRow(
            content = Text(if (reconciliation.inSync) "" else "Out of sync")
          )
        ),
      head = Some(
        Seq(
          HeadCell(
            content = Text("Template Id")
          ),
          HeadCell(
            content = Text("Filename")
          ),
          HeadCell(
            content = Text("Status")
          )
        )
      ),
      firstCellIsHeader = true
    )

  private def newTemplatesTable(reconciliationNew: Map[FormTemplateId, List[Reconciliation.New]]): Table =
    Table(
      rows =
        for {
          (_, reconciliations) <- reconciliationNew.toList.sortBy(_._1.value)
          reconciliation       <- reconciliations
        } yield Seq(
          TableRow(
            content = HtmlContent(uk.gov.hmrc.eeittadminfrontend.views.html.deployment_link_new(reconciliation))
          ),
          TableRow(
            content = Text(reconciliation.filename.value)
          )
        ),
      head = Some(
        Seq(
          HeadCell(
            content = Text("Template Id")
          ),
          HeadCell(
            content = Text("Filename")
          )
        )
      ),
      firstCellIsHeader = true
    )

  private def historyTable(
    rows: NonEmptyList[Seq[TableRow]]
  ): Table = {
    val head = Some(
      Seq(
        HeadCell(
          content = Text("Username")
        ),
        HeadCell(
          content = Text("Deployed at")
        ),
        HeadCell(
          content = Text("Commit sha")
        ),
        HeadCell(
          content = Text("Filename")
        ),
        HeadCell(
          content = Text("Blob sha")
        )
      )
    )
    Table(
      rows = rows.toList,
      head = head,
      firstCellIsHeader = false
    )
  }

  def deploymentsByDate(
    fromDay: Option[String],
    fromMonth: Option[String],
    fromYear: Option[String],
    toDay: Option[String],
    toMonth: Option[String],
    toYear: Option[String]
  ) =
    authorizedRead.async { implicit request =>
      val answers: Map[String, String] = Map(
        "from-day"   -> fromDay.getOrElse(""),
        "from-month" -> fromMonth.getOrElse(""),
        "from-year"  -> fromYear.getOrElse(""),
        "to-day"     -> toDay.getOrElse(""),
        "to-month"   -> toMonth.getOrElse(""),
        "to-year"    -> toYear.getOrElse("")
      ).collect {
        case (field, value) if value.trim.nonEmpty =>
          (field, value.trim)
      }

      val maybeFromDay: Option[String] = answers.get("from-day")
      val maybeFromMonth: Option[String] = answers.get("from-month")
      val maybeFromYear: Option[String] = answers.get("from-year")

      val maybeToDay: Option[String] = answers.get("to-day")
      val maybeToMonth: Option[String] = answers.get("to-month")
      val maybeToYear: Option[String] = answers.get("to-year")

      val fromDateFilter: Validated[Map[String, String], Option[DateFilter]] =
        validateDateFilter("from", maybeFromDay, maybeFromMonth, maybeFromYear, None, None)

      val toDateFilter: Validated[Map[String, String], Option[DateFilter]] =
        validateDateFilter("to", maybeToDay, maybeToMonth, maybeToYear, None, None)

      (fromDateFilter, toDateFilter) match {
        case (Valid(fromDf), Valid(toDf)) =>
          val historyFilter = HistoryFilter(fromDf, toDf)
          val beforeDF = fromDf.map {
            case DateOnly(date)     => DateOnly(date.minusDays(1))
            case DateTime(dateTime) => DateTime(dateTime)
          }
          val priorDeploymentsFilter = HistoryFilter(None, beforeDF)
          val fromDateInput = fromDateTimeComponent(answers, Map.empty[String, String])
          val toDateInput = toDateTimeComponent(answers, Map.empty[String, String])

          for {
            deploymentHistory <- deploymentService.getWithHistoryFilter(historyFilter)
            formTemplateIds = deploymentHistory.groupBy(_.formTemplateId).keySet.toList
            newTemplates <- Future.sequence {
                              formTemplateIds.map { formTemplateId =>
                                deploymentService
                                  .countByTemplateAndDate(formTemplateId, priorDeploymentsFilter)
                                  .map(count => formTemplateId -> (count === 0L))
                              }
                            }
          } yield {
            val table = overviewTableFull(fullOverviewTableRows(deploymentHistory, newTemplates.toMap))
            Ok(deployment_history_overview(table, fromDateInput, toDateInput))
          }
        case (Invalid(fromErrors), Invalid(toErrors)) =>
          val fromDateInput = fromDateTimeComponent(answers, fromErrors)
          val toDateInput = toDateTimeComponent(answers, toErrors)
          Future.successful(
            Ok(deployment_history_overview(overviewTableFull(List.empty[Seq[TableRow]]), fromDateInput, toDateInput))
          )
        case (Valid(_), Invalid(toErrors)) =>
          val fromDateInput = fromDateTimeComponent(answers, Map.empty[String, String])
          val toDateInput = toDateTimeComponent(answers, toErrors)
          Future.successful(
            Ok(deployment_history_overview(overviewTableFull(List.empty[Seq[TableRow]]), fromDateInput, toDateInput))
          )
        case (Invalid(fromErrors), Valid(_)) =>
          val fromDateInput = fromDateTimeComponent(answers, fromErrors)
          val toDateInput = toDateTimeComponent(answers, Map.empty[String, String])
          Future.successful(
            Ok(deployment_history_overview(overviewTableFull(List.empty[Seq[TableRow]]), fromDateInput, toDateInput))
          )
      }
    }

  private def fromDateTimeComponent(answers: Map[String, String], errors: Map[String, String]): DateInput =
    dateTimeComponent("from", "Deployments after date", answers, errors)

  private def toDateTimeComponent(answers: Map[String, String], errors: Map[String, String]): DateInput =
    dateTimeComponent("to", "Deployments before date", answers, errors)

  private def fullOverviewTableRows(
    deploymentRecords: List[DeploymentRecord],
    newMap: Map[FormTemplateId, Boolean]
  ): List[Seq[TableRow]] = {
    val earliest = deploymentRecords.groupBy(_.formTemplateId).map { case (formTemplateId, deployments) =>
      formTemplateId -> deployments.minBy(_.createdAt)
    }
    deploymentRecords.map { deployment =>
      val openLink = uk.gov.hmrc.eeittadminfrontend.views.html.deployment_history_link_open(deployment.formTemplateId)
      val isEarliest = earliest.get(deployment.formTemplateId).forall(rec => rec.createdAt == deployment.createdAt)
      val isNew = newMap.getOrElse(deployment.formTemplateId, true)
      Seq(
        TableRow(
          content = HtmlContent(openLink)
        ),
        TableRow(
          content = Text(if (isNew && isEarliest) "Yes" else "No")
        ),
        TableRow(
          content = Text(DateUtils.formatInstant(deployment.createdAt))
        ),
        TableRow(
          content = Text(deployment.username.value)
        ),
        TableRow(
          content = HtmlContent(
            uk.gov.hmrc.eeittadminfrontend.views.html
              .deployment_link_github_commit(authorization, deployment.commitSha)
          )
        )
      )
    }
  }

  private def overviewTableFull(
    rows: List[Seq[TableRow]]
  ): Table = {
    val head = Some(
      Seq(
        HeadCell(
          content = Text("Template id")
        ),
        HeadCell(
          content = Text("New")
        ),
        HeadCell(
          content = Text("Deployed at")
        ),
        HeadCell(
          content = Text("Deployed by")
        ),
        HeadCell(
          content = Text("Commit SHA")
        )
      )
    )
    Table(
      rows = rows.toList,
      head = head,
      firstCellIsHeader = false
    )
  }

  def deploymentsByDatePost() = authorizedRead.async { implicit request =>
    val answers: Map[String, String] = request.body.asFormUrlEncoded
      .map(_.collect {
        case (field, value :: _) if value.trim.nonEmpty =>
          (field, value.trim)
      })
      .getOrElse(Map.empty[String, String])

    val fromDay: Option[String] = answers.get("from-day")
    val fromMonth: Option[String] = answers.get("from-month")
    val fromYear: Option[String] = answers.get("from-year")

    val toDay: Option[String] = answers.get("to-day")
    val toMonth: Option[String] = answers.get("to-month")
    val toYear: Option[String] = answers.get("to-year")

    Future.successful(
      Redirect(
        routes.DeploymentController.deploymentsByDate(
          fromDay,
          fromMonth,
          fromYear,
          toDay,
          toMonth,
          toYear
        )
      )
    )
  }

}
