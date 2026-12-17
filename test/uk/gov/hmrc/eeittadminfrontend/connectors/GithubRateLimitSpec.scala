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

import java.time.Instant
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

class GithubRateLimitSpec extends AnyFlatSpec with Matchers {

  private val now = Instant.parse("2026-12-15T17:19:58Z")

  "message" should "report the reset time of an exhausted primary limit" in {
    val headers = Map("x-ratelimit-remaining" -> "0", "X-RateLimit-Reset" -> "1797356745")

    GithubRateLimit.message(403, headers, "", now) shouldBe
      Some("GitHub API rate limit exceeded. Try again after 17:45:45 UTC (in about 25 minutes).")
  }

  it should "use Retry-After for secondary limits" in {
    GithubRateLimit.message(429, Map("Retry-After" -> "120"), "", now) shouldBe
      Some("GitHub API rate limit exceeded. Try again after 17:21:58 UTC (in about 2 minutes).")
  }

  it should "recognise the limit from the body when no headers are available" in {
    GithubRateLimit.message(403, Map.empty, "API rate limit exceeded for user ID 1", now) shouldBe
      Some("GitHub API rate limit exceeded. Try again later.")
  }

  it should "ignore other failures" in {
    GithubRateLimit.message(403, Map("x-ratelimit-remaining" -> "10"), "Resource not accessible", now) shouldBe None
    GithubRateLimit.message(404, Map("x-ratelimit-remaining" -> "0"), "Not Found", now) shouldBe None
  }
}
