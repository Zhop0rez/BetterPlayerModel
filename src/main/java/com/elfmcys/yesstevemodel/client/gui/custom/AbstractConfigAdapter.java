package com.elfmcys.yesstevemodel.client.gui.custom;

import com.elfmcys.yesstevemodel.client.gui.custom.configs.CheckboxConfig;
import com.elfmcys.yesstevemodel.client.gui.custom.configs.RadioConfig;
import com.elfmcys.yesstevemodel.client.gui.custom.configs.RangeConfig;
import com.elfmcys.yesstevemodel.util.data.OrderedStringMap;
import com.elfmcys.yesstevemodel.util.data.OrderedStringMapAdapter;
import com.google.gson.*;

import java.lang.reflect.Type;

/**
 * Gson-адаптер для полиморфного AbstractConfig (checkbox/radio/range).
 * Без него кэш метаданных моделей (server_metadata_cache.json) не читался:
 * Gson не может создать абстрактный класс, и кэш пересобирался при каждом запуске.
 */
public class AbstractConfigAdapter implements JsonSerializer<AbstractConfig>, JsonDeserializer<AbstractConfig> {
    // Отдельный Gson без этого адаптера, чтобы не уйти в рекурсию.
    private static final Gson INNER = new GsonBuilder()
            .registerTypeHierarchyAdapter(OrderedStringMap.class, new OrderedStringMapAdapter())
            .create();

    @Override
    public JsonElement serialize(AbstractConfig src, Type typeOfSrc, JsonSerializationContext context) {
        return INNER.toJsonTree(src, src.getClass());
    }

    @Override
    public AbstractConfig deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
        if (!json.isJsonObject()) {
            throw new JsonParseException("AbstractConfig must be an object");
        }
        JsonElement typeEl = json.getAsJsonObject().get("type");
        String type = typeEl == null || typeEl.isJsonNull() ? "" : typeEl.getAsString();
        Class<? extends AbstractConfig> cls = switch (type) {
            case CheckboxConfig.TYPE -> CheckboxConfig.class;
            case RadioConfig.TYPE -> RadioConfig.class;
            case RangeConfig.TYPE -> RangeConfig.class;
            default -> throw new JsonParseException("Unknown config form type: " + type);
        };
        return INNER.fromJson(json, cls);
    }
}
