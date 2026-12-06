package com.elfmcys.yesstevemodel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Минимальная замена класса мода для общих файлов парсера (они пишут в YesSteveModel.LOGGER).
 * В плагине это обычный SLF4J-логгер (slf4j-api идёт вместе с Paper API).
 */
public final class YesSteveModel {
    public static final Logger LOGGER = LoggerFactory.getLogger("BetterPlayerModel");

    private YesSteveModel() {
    }
}
