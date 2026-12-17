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

package uk.gov.hmrc.eeittadminfrontend.connectors

import java.time.{ Duration, Instant, ZoneOffset }
import java.time.format.DateTimeFormatter
import scala.util.Try

object GithubRateLimit {

  private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC)

  /** Returns a user facing message if the response means that Github rate limit has been exceeded. */
  def message(
    statusCode: Int,
    headers: Map[String, String],
    body: String,
    now: Instant = Instant.now()
  ): Option[String] = {
    val lowerCased = headers.map { case (name, value) => name.toLowerCase -> value }
    val retryAfter = lowerCased.get("retry-after").flatMap(v => Try(v.trim.toLong).toOption)
    val limitReached =
      lowerCased.get("x-ratelimit-remaining").exists(_.trim == "0") ||
        retryAfter.isDefined ||
        body.toLowerCase.contains("rate limit")

    Option.when((statusCode == 403 || statusCode == 429) && limitReached) {
      val resetAt: Option[Instant] =
        retryAfter
          .map(now.plusSeconds)
          .orElse(lowerCased.get("x-ratelimit-reset").flatMap(v => Try(Instant.ofEpochSecond(v.trim.toLong)).toOption))

      resetAt.fold("GitHub API rate limit exceeded. Try again later.") { reset =>
        val minutes = math.max(1L, Duration.between(now, reset).toMinutes)
        s"GitHub API rate limit exceeded. Try again after ${timeFormat.format(reset)} UTC (in about $minutes minutes)."
      }
    }
  }
}
