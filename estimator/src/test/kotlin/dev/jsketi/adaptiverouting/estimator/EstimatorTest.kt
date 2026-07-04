package dev.jsketi.adaptiverouting.estimator

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EstimatorTest {
    @Test
    fun placeholder_returnsMarker() {
        assertEquals("estimator-core", Estimator().placeholder())
    }
}
