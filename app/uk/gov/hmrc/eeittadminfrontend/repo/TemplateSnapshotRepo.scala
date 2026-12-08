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

package uk.gov.hmrc.eeittadminfrontend.repo

import cats.syntax.all._
import com.google.inject.ImplementedBy
import com.mongodb.{ ErrorCategory, MongoWriteException }
import java.io.{ ByteArrayInputStream, ByteArrayOutputStream, OutputStreamWriter }
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.util.zip.{ GZIPInputStream, GZIPOutputStream }
import javax.inject.{ Inject, Singleton }
import org.mongodb.scala.Observable
import org.mongodb.scala.bson.{ BsonDocument, BsonNull, BsonObjectId, BsonValue, ObjectId }
import org.mongodb.scala.gridfs.GridFSBucket
import org.mongodb.scala.model.Filters.{ and, equal, exists }
import org.mongodb.scala.model.{ FindOneAndUpdateOptions, UpdateOptions }
import org.mongodb.scala.model.Updates.{ combine, set, unset }
import org.slf4j.LoggerFactory
import play.api.libs.json.Json
import uk.gov.hmrc.eeittadminfrontend.models.github.{ Authorization, TemplateSnapshot }
import uk.gov.hmrc.mongo.play.PlayMongoComponent

import scala.concurrent.{ ExecutionContext, Future }
import scala.util.Using

@ImplementedBy(classOf[MongoTemplateSnapshotRepo])
trait TemplateSnapshotRepo {
  def pointer: Future[Option[TemplateSnapshotRepo.Pointer]]
  def read(id: ObjectId): Future[TemplateSnapshot]
  def publish(expected: Option[TemplateSnapshotRepo.Pointer], snapshot: TemplateSnapshot): Future[ObjectId]
  def clear(): Future[Unit]
}

object TemplateSnapshotRepo {
  case class Pointer(revision: ObjectId, current: Option[ObjectId], metadata: Option[TemplateSnapshot.Metadata] = None)
}

@Singleton
class MongoTemplateSnapshotRepo @Inject() (mongo: PlayMongoComponent, authorization: Authorization)(implicit
  ec: ExecutionContext
) extends TemplateSnapshotRepo {
  import TemplateSnapshotRepo.Pointer

  private val logger = LoggerFactory.getLogger(getClass)
  private val key = s"${authorization.repoOwner}/${authorization.repoName}:main:v1"
  private val manifests = mongo.database.getCollection[BsonDocument]("githubTemplateCache")
  private val files = GridFSBucket(mongo.database, "githubTemplateSnapshots")
  private val byKey = equal("_id", key)

  private def manifest: Future[Option[BsonDocument]] = manifests.find(byKey).first().headOption()

  private def objectId(doc: BsonDocument, key: String): Option[ObjectId] =
    Option(doc.get(key)).filter(_.isObjectId).map(_.asObjectId().getValue)

  override def pointer: Future[Option[Pointer]] =
    manifest.flatMap(_.traverse { doc =>
      val revision = doc.getObjectId("revision").getValue
      val current = objectId(doc, "current")
      current match {
        case Some(id) if objectId(doc, "metadataSnapshotId").contains(id) =>
          val metadata = Json.parse(doc.getDocument("snapshotMetadata").toJson).as[TemplateSnapshot.Metadata]
          Future.successful(Pointer(revision, current, Some(metadata)))
        case Some(id) =>
          // Backfill old manifests without rewriting the snapshot or changing its revision.
          read(id).flatMap { snapshot =>
            val metadata = snapshot.metadata
            manifests
              .updateOne(and(byKey, equal("revision", BsonObjectId(revision))), metadataUpdate(id, metadata))
              .toFuture()
              .map(_ => Pointer(revision, current, Some(metadata)))
          }
        case None => Future.successful(Pointer(revision, None))
      }
    })

  private def metadataUpdate(id: ObjectId, metadata: TemplateSnapshot.Metadata) =
    combine(
      set("metadataSnapshotId", BsonObjectId(id)),
      set("snapshotMetadata", BsonDocument(Json.stringify(Json.toJson(metadata))))
    )

  override def read(id: ObjectId): Future[TemplateSnapshot] =
    (files.downloadToObservable(id): Observable[ByteBuffer]).toFuture().map { chunks =>
      val compressed = new ByteArrayOutputStream()
      chunks.foreach { chunk =>
        val bytes = new Array[Byte](chunk.remaining())
        chunk.get(bytes)
        compressed.write(bytes)
      }
      val data = Using.resource(new GZIPInputStream(new ByteArrayInputStream(compressed.toByteArray)))(Json.parse)
      TemplateSnapshot.read(data).get
    }

  override def publish(expected: Option[Pointer], snapshot: TemplateSnapshot): Future[ObjectId] =
    manifest.flatMap { previous =>
      if (previous.map(_.getObjectId("revision").getValue) != expected.map(_.revision))
        Future.failed(new IllegalStateException("Another admin instance already refreshed the template cache; retry"))
      else
        upload(snapshot).flatMap { id =>
          val matchesCurrent =
            expected.fold(exists("revision", false))(head => equal("revision", BsonObjectId(head.revision)))
          val update = combine(
            set("revision", BsonObjectId(id)),
            set("current", BsonObjectId(id)),
            set("previous", expected.flatMap(_.current).fold[BsonValue](BsonNull())(BsonObjectId(_))),
            metadataUpdate(id, snapshot.metadata)
          )
          // Only a fully uploaded snapshot can become current. The compare-and-set prevents stale writers winning.
          manifests
            .updateOne(and(byKey, matchesCurrent), update, new UpdateOptions().upsert(expected.isEmpty))
            .toFuture()
            .recoverWith {
              case error: MongoWriteException
                  if expected.isEmpty && error.getError.getCategory == ErrorCategory.DUPLICATE_KEY =>
                discard(id)
                Future.failed(
                  new IllegalStateException("Another admin instance already changed the template cache; retry", error)
                )
            }
            .flatMap { result =>
              if (result.getMatchedCount == 1 || result.getUpsertedId != null) {
                previous.flatMap(objectId(_, "previous")).foreach(discard)
                Future.successful(id)
              } else {
                discard(id)
                Future.failed(
                  new IllegalStateException("Another admin instance already refreshed the template cache; retry")
                )
              }
            }
        }
    }

  override def clear(): Future[Unit] =
    manifests
      .findOneAndUpdate(
        byKey,
        combine(
          set("revision", BsonObjectId(new ObjectId())),
          unset("current"),
          unset("previous"),
          unset("metadataSnapshotId"),
          unset("snapshotMetadata")
        ),
        new FindOneAndUpdateOptions().upsert(true)
      )
      .headOption()
      .map { previous =>
        previous.foreach { doc =>
          List("current", "previous").flatMap(objectId(doc, _)).foreach(discard)
        }
      }

  private def upload(snapshot: TemplateSnapshot): Future[ObjectId] =
    Future {
      val compressed = new ByteArrayOutputStream()
      Using.resource(new OutputStreamWriter(new GZIPOutputStream(compressed), UTF_8)) { writer =>
        writer.write(Json.stringify(TemplateSnapshot.write(snapshot)))
      }
      ByteBuffer.wrap(compressed.toByteArray)
    }.flatMap(buffer => (files.uploadFromObservable(key, Observable(Seq(buffer))): Observable[ObjectId]).head())

  private def discard(id: ObjectId): Unit =
    files
      .delete(id)
      .toFuture()
      .failed
      .foreach(error => logger.warn(s"Could not remove obsolete template snapshot $id", error))
}
