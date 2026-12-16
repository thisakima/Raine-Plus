package ru.rainedev.raine.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Инструмент, доступный модели. Действовать она может только через них. */
public record Tool(String name, String description, ObjectNode parameters, ContextualHandler handler,
                   BooleanSupplier scope, Runnable beforeValidation) {
    public Tool(String name, String description, ObjectNode parameters, ContextualHandler handler,
                BooleanSupplier scope) {
        this(name, description, parameters, handler, scope, () -> {});
    }

    /** Сброс привязки при попытке сменить контекст, даже если аргументы повреждены. */
    public Tool beforeValidation(Runnable reset) {
        return new Tool(name, description, parameters, handler, scope, reset);
    }

    public Tool(String name, String description, ObjectNode parameters, ContextualHandler handler) {
        this(name, description, parameters, handler, null);
    }

    /** Same action with a distinct name in the model's tool list. */
    Tool renamed(String newName) {
        return new Tool(newName, description, parameters, handler, scope, beforeValidation);
    }

    /** Visible and callable only while the owning context is active. */
    public Tool inScope(BooleanSupplier active) {
        return new Tool(name, description, parameters, handler, active, beforeValidation);
    }

    boolean available() {
        return scope == null || scope.getAsBoolean();
    }

    /**
     * Обработчик, которому нужен набор инструментов текущего хода. Открытие чата
     * добавляет в него отправку — и она обязана исчезнуть вместе с этим ходом,
     * иначе сообщение уйдёт в чат, открытый когда-то раньше.
     */
    @FunctionalInterface
    public interface ContextualHandler {
        String call(JsonNode arguments, java.util.function.Consumer<Tool> addTool);
    }

    @FunctionalInterface
    public interface Handler {
        /**
         * @return текст результата — его увидит модель
         * @throws LowQualityException если результат вышел плохим и стоит попробовать иначе
         */
        String call(JsonNode arguments);
    }

    /** Описание в формате, который понимает OpenAI-совместимый эндпоинт. */
    public ObjectNode asJson() {
        ObjectNode function = JsonNodeFactory.instance.objectNode();
        function.put("name", name);
        function.put("description", wireDescription(description));
        function.set("parameters", parameters);

        ObjectNode root = JsonNodeFactory.instance.objectNode();
        root.put("type", "function");
        root.set("function", function);
        return root;
    }

    /**
     * Описание на проводе: первое предложение, обрезанное до ~240 символов.
     * Длинные описания (до 800+ символов про «record how something made you
     * feel so it carries…») на 178 инструментах съедали ~30 КБ каждого
     * запроса и — главное — учили модель справочному тону: она читала
     * канцелярский каталог и отвечала так же. Полное описание остаётся в
     * коде и в подсказках; на провод идёт суть в одно предложение.
     */
    static String wireDescription(String description) {
        if (description == null) return "";
        String flat = description.replaceAll("\\s+", " ").strip();
        if (flat.length() <= 240) return flat;
        int cut = flat.indexOf(". ", 120);
        if (cut < 0 || cut > 240) cut = 237;
        // head, а не substring: обрезка в середине эмодзи оставляла бы
        // непарный суррогат в описании инструмента на проводе (шлюз — 400)
        String head = ru.rainedev.raine.phone.ControlMarkers.head(flat, cut).strip();
        return head.endsWith(".") ? head : head + "…";
    }

    public static Builder named(String name) {
        return new Builder(name);
    }

    /** Инструмент без параметров — например, «подождать». */
    public static Tool simple(String name, String description, Handler handler) {
        return named(name).describedAs(description).build(handler);
    }

    /** Вызов без набора инструментов — для тестов и простых случаев. */
    public String call(JsonNode arguments) {
        return handler.call(arguments, added -> { });
    }

    public static final class Builder {

        private final String name;
        private String description = "";
        private final Map<String, ObjectNode> properties = new LinkedHashMap<>();
        private final java.util.List<String> required = new java.util.ArrayList<>();

        private Builder(String name) {
            this.name = name;
        }

        public Builder describedAs(String description) {
            this.description = description;
            return this;
        }

        public Builder requiredString(String property, String description) {
            return property(property, "string", description, true);
        }

        public Builder optionalString(String property, String description) {
            return property(property, "string", description, false);
        }

        public Builder requiredInteger(String property, String description) {
            return property(property, "integer", description, true);
        }

        /** Дробное необязательное число: тайминги, задержки, длительности. */
        public Builder optionalNumber(String property, String description) {
            return property(property, "number", description, false);
        }

        public Builder optionalInteger(String property, String description) {
            return property(property, "integer", description, false);
        }

        public Builder requiredStringArray(String property, String description) {
            return array(property, description, "string", true);
        }

        public Builder requiredIntegerArray(String property, String description) {
            return array(property, description, "integer", true);
        }

        private Builder array(String property, String description, String itemType, boolean required) {
            property(property, "array", description, required);
            properties.get(property).putObject("items").put("type", itemType);
            return this;
        }

        /** С булевыми параметрами модели справляются надёжнее, чем со строкой «true». */
        public Builder optionalBoolean(String property, String description) {
            return property(property, "boolean", description, false);
        }

        public Builder requiredBoolean(String property, String description) {
            return property(property, "boolean", description, true);
        }

        private Builder property(String property, String type, String description, boolean isRequired) {
            ObjectNode node = JsonNodeFactory.instance.objectNode();
            node.put("type", type);
            node.put("description", description);
            properties.put(property, node);
            if (isRequired) {
                required.add(property);
            }
            return this;
        }

        public Tool build(Handler handler) {
            return buildContextual((arguments, addTool) -> handler.call(arguments));
        }

        /** Для инструментов, которые открывают доступ к другим инструментам. */
        public Tool buildContextual(ContextualHandler handler) {
            ObjectNode parameters = JsonNodeFactory.instance.objectNode();
            parameters.put("type", "object");
            ObjectNode props = parameters.putObject("properties");
            properties.forEach(props::set);
            parameters.putArray("required").addAll(required.stream().map(JsonNodeFactory.instance::textNode).toList());
            parameters.put("additionalProperties", false);
            return new Tool(name, description, parameters, handler);
        }
    }
}
