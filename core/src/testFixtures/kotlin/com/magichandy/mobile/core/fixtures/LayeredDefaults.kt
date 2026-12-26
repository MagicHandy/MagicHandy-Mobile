package com.magichandy.mobile.core.fixtures

/** Only the two new-score defaults differ from the immutable alpha.89 prompt captures. */
public fun String.withFreshLayeredDefaults(): String =
    replace(
            """"pace_variation_percent":12,"speed_percent":25""",
            """"pace_variation_percent":14,"speed_percent":25""",
        )
        .replace(
            """"axis":"pace","amount_percent":20,"period_cycles":22""",
            """"axis":"pace","amount_percent":8,"period_cycles":22""",
        )
