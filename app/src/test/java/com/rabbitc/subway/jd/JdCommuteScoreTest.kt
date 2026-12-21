package com.rabbitc.subway.jd

import com.rabbitc.subway.jd.commute.JdCommute
import com.rabbitc.subway.jd.parse.JdFields
import com.rabbitc.subway.jd.parse.JobScorer
import com.rabbitc.subway.jd.parse.ScoringConfig
import com.rabbitc.subway.jd.parse.UserProfile
import org.junit.Assert.assertTrue
import org.junit.Test

/** 地铁通勤必须进入评分：只要 ok=true，通勤分就不能是 0。 */
class JdCommuteScoreTest {

    /**
     * 地铁。
     */
    @Test
    fun `metro commute contributes a positive score`() {
        val cfg = ScoringConfig(commuteFull = 80.0)
        val fields = JdFields(
            title = "嵌入式软件工程师",
            salary = "15-25K",
            city = "深圳",
            district = "宝安区",
        )
        val commute = JdCommute(
            homeStation = "应人石",
            companyStation = "宝安",
            metroMinutes = 44.0,
            totalMinutes = 59.0,
            transfers = 1,
            fare = 6.0,
            stationKm = 0.8,
            homeToCompanyKm = 22.0,
            ok = true,
        )

        val analysis = JdAnalyzer.evaluate(
            fields, commute, UserProfile(), JobScorer.CommuteMode.METRO, cfg,
        )

        assertTrue("地铁 59 分钟应得到正的通勤分", analysis.score.commute.score > 0.0)
    }
}
