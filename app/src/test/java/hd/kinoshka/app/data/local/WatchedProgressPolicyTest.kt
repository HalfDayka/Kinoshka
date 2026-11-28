package hd.kinoshka.app.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class WatchedProgressPolicyTest {
  @Test
  fun rewatchOfAnEarlierEpisodeKeepsTheStoredHighWaterMark() {
    assertEquals(10, WatchedProgressPolicy.effectiveEpisodes(5, 10))
    assertEquals(2, WatchedProgressPolicy.effectiveSeasons(1, 2))
  }

  @Test
  fun aGenuinelyLaterEpisodeRaisesTheMark() {
    assertEquals(11, WatchedProgressPolicy.effectiveEpisodes(11, 10))
    assertEquals(3, WatchedProgressPolicy.effectiveSeasons(3, 2))
  }

  @Test
  fun firstWatchUsesTheCurrentEpisode() {
    assertEquals(4, WatchedProgressPolicy.effectiveEpisodes(4, null))
    assertEquals(1, WatchedProgressPolicy.effectiveSeasons(1, null))
  }
}
