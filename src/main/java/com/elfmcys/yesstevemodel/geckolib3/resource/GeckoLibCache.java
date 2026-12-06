package com.elfmcys.yesstevemodel.geckolib3.resource;

import com.elfmcys.yesstevemodel.client.animation.molang.TLMBinding;
import com.elfmcys.yesstevemodel.client.animation.molang.YSMBinding;
import com.elfmcys.yesstevemodel.client.animation.molang.ArgsVariable;
import com.elfmcys.yesstevemodel.geckolib3.core.molang.MolangParser;
import com.elfmcys.yesstevemodel.geckolib3.core.molang.builtin.MathBinding;
import com.elfmcys.yesstevemodel.geckolib3.core.molang.builtin.QueryBinding;
import com.elfmcys.yesstevemodel.geckolib3.core.molang.value.IValue;
import com.elfmcys.yesstevemodel.client.animation.molang.CtrlBinding;
import com.elfmcys.yesstevemodel.client.animation.molang.FnBinding;
import com.elfmcys.yesstevemodel.molang.parser.ParseException;
import org.apache.commons.lang3.concurrent.ConcurrentException;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.regex.Pattern;

public class GeckoLibCache {

    private static final ConcurrentLinkedQueue<MolangParser> PARSER_POOL = new ConcurrentLinkedQueue<>();

    // Ленивая инициализация теперь потокобезопасна: модели собираются параллельно
    // (LazyModelAssembly / загрузчик), а обычный HashMap с проверкой isEmpty()
    // мог инициализироваться дважды или отдать частично заполненную карту.
    private static volatile Map<String, Object> EXTRA_BINDING;

    private static volatile Map<String, Object> bindings;

    private static final Pattern ROAMING_VAR_PATTERN = Pattern.compile("^([;\\s]*(v|variable)\\.roaming\\.[A-Za-z0-9_]+\\s*=[^;]+[;\\s]*)+$", 2);

    public static MolangParser getMolangParser() {
        MolangParser parser = PARSER_POOL.poll();
        if (parser == null) {
            return createMolangParser();
        }
        return parser;
    }

    public static void releaseParser(MolangParser parser) {
        parser.reset();
        PARSER_POOL.add(parser);
    }

    public static IValue parseSimpleExpression(String molangExpression) throws ParseException {
        MolangParser parser = getMolangParser();
        try {
            return parser.parseExpressionUnsafe(molangExpression, false);
        } finally {
            releaseParser(parser);
        }
    }

    private static Map<String, Object> extraBindings() {
        Map<String, Object> extra = EXTRA_BINDING;
        if (extra == null) {
            synchronized (GeckoLibCache.class) {
                extra = EXTRA_BINDING;
                if (extra == null) {
                    HashMap<String, Object> map = new HashMap<>();
                    try {
                        map.put("ysm", YSMBinding.INSTANCE.get());
                        map.put("ctrl", CtrlBinding.INSTANCE.get());
                        map.put("tlm", TLMBinding.INSTANCE.get());
                        map.put("args", ArgsVariable.INSTANCE);
                    } catch (ConcurrentException e) {
                        throw new RuntimeException(e);
                    }
                    extra = java.util.Collections.unmodifiableMap(map);
                    EXTRA_BINDING = extra;
                }
            }
        }
        return extra;
    }

    private static MolangParser createMolangParser() {
        HashMap<String, Object> map = new HashMap<>(extraBindings());
        map.put("fn", new FnBinding());
        return new MolangParser(map);
    }

    /**
     * Парсит выражение пулом парсеров и всегда возвращает парсер обратно.
     * Раньше YSMClientMapper брал парсер и не возвращал его, поэтому на каждое
     * выражение модели создавался новый парсер с копией карты биндингов.
     */
    public static IValue parseExpression(String molangExpression, boolean isScript) {
        MolangParser parser = getMolangParser();
        try {
            return parser.parseExpression(molangExpression, isScript);
        } finally {
            releaseParser(parser);
        }
    }

    public static Map<String, Object> getGlobalBindings() {
        Map<String, Object> result = bindings;
        if (result == null) {
            synchronized (GeckoLibCache.class) {
                result = bindings;
                if (result == null) {
                    HashMap<String, Object> map = new HashMap<>(extraBindings());
                    map.put("math", MathBinding.INSTANCE);
                    map.put("q", QueryBinding.INSTANCE);
                    result = java.util.Collections.unmodifiableMap(map);
                    bindings = result;
                }
            }
        }
        return result;
    }

    public static boolean isRoamingVariableAssignment(String str) {
        return ROAMING_VAR_PATTERN.matcher(str).find();
    }
}
