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
import play.api.libs.json.Json

import java.time.Instant
import java.time.temporal.ChronoUnit

class DmsMetadataBulkUpdateSessionSpec extends AnyWordSpecLike with Matchers {

  private def file(name: String, formId: String, matched: Boolean, subDirectory: Option[String] = None) =
    DmsMetadataFileMatch(name, subDirectory, Some(formId), Some("QUEUE"), matched)

  private val previous = List(
    DmsMetadataEnvelopeMatch(
      "e1",
      List(file("a-metadata.xml", "BAD", matched = true), file("b-metadata.xml", "OK", matched = false, Some("p1"))),
      matched = true,
      None
    ),
    DmsMetadataEnvelopeMatch("e2", List(file("c-metadata.xml", "BAD", matched = true)), matched = true, None)
  )

  private def sel(envelopeId: String, name: String, subDirectory: Option[String] = None) =
    DmsMetadataFileSelection(envelopeId, name, subDirectory)

  "matchedFiles" should {
    "select only matched files" in {
      DmsMetadataBulkUpdateSession.matchedFiles(previous) mustBe List(
        sel("e1", "a-metadata.xml"),
        sel("e2", "c-metadata.xml")
      )
    }
  }

  "format" should {
    val now = Instant.now.truncatedTo(ChronoUnit.MILLIS)
    val session = DmsMetadataBulkUpdateSession(
      _id = "id",
      createdBy = "user",
      createdAt = now,
      lastUpdatedBy = "user",
      lastUpdated = now,
      uploadedFileName = Some("ids.csv"),
      ticketReference = "INC123",
      criteria = DmsMetadataBulkUpdateCriteria(List("BAD"), Nil, Some("GOOD"), None),
      envelopeIds = List("e1", "e2"),
      envelopeCount = 2,
      matches = previous,
      lastCheckedAt = Some(now),
      selectedFiles = DmsMetadataBulkUpdateSession.matchedFiles(previous),
      status = DmsMetadataBulkUpdateStatus.Submitting,
      results = List(DmsMetadataEnvelopeUpdateResult("e1", previous.head.files.take(1), List("w1"), None)),
      inFlightEnvelopeIds = List("e2"),
      jobHeartbeat = Some(now),
      counts = DmsMetadataBulkUpdateCounts(checked = 2, files = 3, matchedFiles = 2, processed = 1)
    )

    "round trip a session using gform's API format" in {
      val json = Json.toJson(session)
      (json \ "status").as[String] mustBe "Submitting"
      (json \ "createdAt").as[String] mustBe now.toString
      json.as[DmsMetadataBulkUpdateSession] mustBe session
    }

    "read a summary from a full session" in {
      val summary = Json.toJson(session).as[DmsMetadataBulkUpdateSessionSummary]
      summary.envelopeCount mustBe 2
      summary.counts.processed mustBe 1
      summary.status mustBe DmsMetadataBulkUpdateStatus.Submitting
      summary.ticketReference mustBe "INC123"
    }

    "read a session saved before progress tracking was added" in {
      val legacy = Json.toJson(session).as[play.api.libs.json.JsObject] -
        "envelopeCount" - "pendingMatches" - "inFlightEnvelopeIds" - "jobHeartbeat" - "counts"
      val read = legacy.as[DmsMetadataBulkUpdateSession]
      read.counts mustBe DmsMetadataBulkUpdateCounts()
      read.jobHeartbeat mustBe None
    }
  }

  "isStalled" should {
    "only be true for a running session whose heartbeat is older than the threshold" in {
      val now = Instant.now
      val base = DmsMetadataBulkUpdateSession(
        _id = "id",
        createdBy = "u",
        createdAt = now,
        lastUpdatedBy = "u",
        lastUpdated = now,
        uploadedFileName = None,
        ticketReference = "INC123",
        criteria = DmsMetadataBulkUpdateCriteria(Nil, Nil, None, None),
        envelopeIds = Nil,
        status = DmsMetadataBulkUpdateStatus.Checking,
        jobHeartbeat = Some(now.minusSeconds(600))
      )
      base.isStalled(now) mustBe true
      base.copy(jobHeartbeat = Some(now.minusSeconds(60))).isStalled(now) mustBe false
      base.copy(status = DmsMetadataBulkUpdateStatus.InReview).isStalled(now) mustBe false
    }
  }

  "DmsMetadataFileMatch values after an update" should {
    val criteria = DmsMetadataBulkUpdateCriteria(Nil, Nil, Some("GOOD"), None)
    "use the recorded new values" in {
      val f = DmsMetadataFileMatch("a", None, Some("BAD"), Some("Q"), matched = true, Some("NEW"), Some("Q2"))
      f.formIdAfter(criteria) mustBe Some("NEW")
      f.classificationTypeAfter(criteria) mustBe Some("Q2")
    }
    "fall back to the correct values for results saved before they were recorded" in {
      val f = file("a", "BAD", matched = true)
      f.formIdAfter(criteria) mustBe Some("GOOD")
      f.classificationTypeAfter(criteria) mustBe Some("QUEUE")
      f.copy(formId = None).formIdAfter(criteria) mustBe None
    }
    "read a result without the new values" in {
      val json = Json.toJson(file("a", "BAD", matched = true)).as[play.api.libs.json.JsObject]
      (json - "newFormId").as[DmsMetadataFileMatch] mustBe file("a", "BAD", matched = true)
    }
  }

  "reviewedFiles" should {
    "list an envelope's selected files with their reviewed values" in {
      val session = DmsMetadataBulkUpdateSession(
        _id = "id",
        createdBy = "u",
        createdAt = Instant.now,
        lastUpdatedBy = "u",
        lastUpdated = Instant.now,
        uploadedFileName = None,
        ticketReference = "INC123",
        criteria = DmsMetadataBulkUpdateCriteria(Nil, Nil, None, None),
        envelopeIds = List("e1", "e2"),
        status = DmsMetadataBulkUpdateStatus.Submitted,
        matches = previous,
        selectedFiles = List(sel("e1", "b-metadata.xml", Some("p1")))
      )
      session.reviewedFiles("e1") mustBe List(previous.head.files(1))
      session.reviewedFiles("e2") mustBe Nil
    }
  }

  "DmsMetadataFileMatch.displayName" should {
    "drop trailing - or _ from the sub directory prefix" in {
      DmsMetadataFileMatch.displayName(Some("abc-"), "x-metadata.xml") mustBe "abc/x-metadata.xml"
      DmsMetadataFileMatch.displayName(Some("abc_"), "x-metadata.xml") mustBe "abc/x-metadata.xml"
      DmsMetadataFileMatch.displayName(Some("a-b"), "x-metadata.xml") mustBe "a-b/x-metadata.xml"
      DmsMetadataFileMatch.displayName(None, "x-metadata.xml") mustBe "x-metadata.xml"
    }
  }

  "review paging" should {
    val now = Instant.now
    val matches = (1 to 250).toList.map(i =>
      DmsMetadataEnvelopeMatch(
        s"e$i",
        List(file(s"e$i-metadata.xml", "BAD", matched = i % 2 == 0)),
        matched = i % 2 == 0,
        None
      )
    )
    val session = DmsMetadataBulkUpdateSession(
      _id = "id",
      createdBy = "u",
      createdAt = now,
      lastUpdatedBy = "u",
      lastUpdated = now,
      uploadedFileName = None,
      ticketReference = "INC123",
      criteria = DmsMetadataBulkUpdateCriteria(Nil, Nil, None, None),
      envelopeIds = matches.map(_.envelopeId),
      matches = matches,
      selectedFiles = DmsMetadataBulkUpdateSession.matchedFiles(matches),
      status = DmsMetadataBulkUpdateStatus.InReview
    )
    def sel(id: String) = DmsMetadataFileSelection(id, s"$id-metadata.xml", None)

    "split envelopes into pages" in {
      val size = DmsMetadataBulkUpdateSession.reviewPageSize
      session.reviewPageCount mustBe math.ceil(250.0 / size).toInt
      session.reviewPage(0).map(_.envelopeId).take(1) mustBe List("e1")
      session.reviewPage(1).map(_.envelopeId).take(1) mustBe List(s"e${size + 1}")
      (0 until session.reviewPageCount).flatMap(session.reviewPage).size mustBe 250
      session.copy(matches = Nil).reviewPageCount mustBe 1
    }

    "apply the posted page's choices and keep the selection on other pages" in {
      val merged = session.mergeSelection(List(sel("e1") -> true, sel("e2") -> false, sel("unknown") -> true))
      merged must contain(sel("e1"))
      merged must not contain sel("e2")
      merged must not contain sel("unknown")
      merged must contain(sel("e250"))
      merged.size mustBe 125
    }
  }

  "paginationItems" should {
    import DmsMetadataBulkUpdateSession.paginationItems
    def render(items: List[Option[Int]]) = items.map(_.fold("...")(p => (p + 1).toString)).mkString(" ")

    "show every page when there are 7 or fewer" in {
      render(paginationItems(0, 1)) mustBe "1"
      render(paginationItems(2, 5)) mustBe "1 2 3 4 5"
      render(paginationItems(0, 7)) mustBe "1 2 3 4 5 6 7"
      render(paginationItems(6, 7)) mustBe "1 2 3 4 5 6 7"
      render(paginationItems(0, 8)) mustBe "1 2 ... 8"
    }
    "show the first, last and adjacent pages with ellipses for gaps" in {
      render(paginationItems(8, 667)) mustBe "1 ... 8 9 10 ... 667"
      render(paginationItems(0, 667)) mustBe "1 2 ... 667"
      render(paginationItems(666, 667)) mustBe "1 ... 666 667"
    }
    "show a single missing page instead of an ellipsis" in {
      render(paginationItems(3, 20)) mustBe "1 2 3 4 5 ... 20"
      render(paginationItems(16, 20)) mustBe "1 ... 16 17 18 19 20"
    }
  }
}
