package com.electronwill.nightconfig.core.conversion;

import com.electronwill.nightconfig.core.Config;
import com.electronwill.nightconfig.core.ConfigFormat;
import com.electronwill.nightconfig.core.EnumGetMethod;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import org.tabooproject.reflex.ClassMethod;
import org.tabooproject.reflex.Reflex;
import org.tabooproject.reflex.ReflexClass;
import org.tabooproject.reflex.UnsafeAccess;
import taboolib.common.TabooLib;
import taboolib.module.configuration.*;

import java.lang.reflect.Type;
import java.lang.reflect.*;
import java.util.*;
import java.util.function.Supplier;

/**
 * Converts Java objects to configs and vice-versa.
 *
 * @author TheElectronWill
 */
@SuppressWarnings("ALL")
public final class ObjectConverter {

    private static final int MAX_DEPTH = 64;

    private final boolean bypassTransient, bypassFinal;
    private boolean ignoreConstructor = false;
    private final Map<Class<?>, InnerConverter> innerConverterCache = new HashMap<>();

    /**
     * Creates a new ObjectConverter with advanced parameters.
     *
     * @param bypassTransient {@code true} to use (parse or write) a field even if it's transient
     * @param bypassFinal     {@code true} to write a field even if it's final
     */
    public ObjectConverter(boolean bypassTransient, boolean bypassFinal) {
        this.bypassTransient = bypassTransient;
        this.bypassFinal = bypassFinal;
    }

    /**
     * Creates a new ObjectConverter with the default parameters. This is equivalent to {@code
     * new ObjectConverter(false, true)}.
     *
     * @see #ObjectConverter(boolean, boolean)
     */
    public ObjectConverter() {
        this(false, true);
    }

    public ObjectConverter(boolean ignoreConstructor) {
        this(false, true);
        setIgnoreConstructor(ignoreConstructor);
    }

    public ObjectConverter setIgnoreConstructor(boolean ignoreConstructor) {
        this.ignoreConstructor = ignoreConstructor;
        return this;
    }

    /**
     * Converts an Object to a Config.
     *
     * @param o           the object to convert
     * @param destination the Config where to put the values into
     */
    public void toConfig(Object o, Config destination) {
        Objects.requireNonNull(o, "The object must not be null.");
        Objects.requireNonNull(destination, "The config must not be null.");
        Class<?> clazz = o.getClass();
        List<String> annotatedPath = AnnotationUtils.getPath(clazz);
        if (annotatedPath != null) {
            destination = destination.getRaw(annotatedPath);
        }
        convertToConfig(o, clazz, destination);
    }

    public void toConfig(Class<?> clazz, Config destination) {
        Objects.requireNonNull(destination, "The config must not be null.");
        List<String> annotatedPath = AnnotationUtils.getPath(clazz);
        if (annotatedPath != null) {
            destination = destination.getRaw(annotatedPath);
        }
        convertToConfig(null, clazz, destination);
    }

    /**
     * Converts an Object to a Config.
     *
     * @param o                   the object to convert
     * @param destinationSupplier a Supplier that provides the Config where to put the values into
     * @param <C>                 the destination's type
     * @return the Config obtained from the Supplier
     */
    public <C extends Config> C toConfig(Object o, Supplier<C> destinationSupplier) {
        C destination = destinationSupplier.get();
        toConfig(o, destination);
        return destination;
    }

    public <C extends Config> C toConfig(Class<?> clazz, Supplier<C> destinationSupplier) {
        C destination = destinationSupplier.get();
        toConfig(clazz, destination);
        return destination;
    }

    /**
     * Converts a Config to an Object.
     *
     * @param config      the config to convert
     * @param destination the Object where to put the values into
     */
    public void toObject(UnmodifiableConfig config, Object destination) {
        Objects.requireNonNull(config, "The config must not be null.");
        Objects.requireNonNull(destination, "The object must not be null.");
        Class<?> clazz = destination.getClass();
        List<String> annotatedPath = AnnotationUtils.getPath(clazz);
        if (annotatedPath != null) {
            config = config.getRaw(annotatedPath);
        }
        convertToObject(config, destination, clazz);
    }

    /**
     * Converts a Config to an Object.
     *
     * @param config              the config to convert
     * @param destinationSupplier a Supplier that provides the Object where to put the values into
     * @param <O>                 the destination's type
     * @return the object obtained from the Supplier
     */
    public <O> O toObject(UnmodifiableConfig config, Supplier<O> destinationSupplier) {
        O destination = destinationSupplier.get();
        toObject(config, destination);
        return destination;
    }

    /**
     * Converts an Object to a Config. The {@link #bypassTransient} setting applies.
     */
    private void convertToConfig(Object object, Class<?> clazz, Config destination) {
        convertToConfig(object, clazz, destination, new IdentityHashMap<>(), 0);
    }

    /**
     * Converts an Object to a Config. The {@link #bypassTransient} setting applies.
     */
    private void convertToConfig(Object object, Class<?> clazz, Config destination, IdentityHashMap<Object, Boolean> visiting, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalStateException("ObjectConverter exceeded maximum nesting depth (" + MAX_DEPTH + ") while converting " + clazz.getName());
        }
        if (object != null && visiting.put(object, Boolean.TRUE) != null) {
            return;
        }
        try {
            // This loop walks through the class hierarchy, see clazz = clazz.getSuperclass(); at the end
            while (clazz != Object.class) {
                // 获取内置转换器
                InnerConverter innerConverter = getInnerConverter(clazz);
                // This loop walks through the fields of the class
                for (Field field : clazz.getDeclaredFields()) {
                    // --- Checks modifiers ---
                    if (field.isSynthetic()) {
                        continue;// Skip compiler-generated synthetic fields such as inner class this$0
                    }
                    final int fieldModifiers = field.getModifiers();
                    if (object != null ? Modifier.isStatic(fieldModifiers) : !Modifier.isStatic(fieldModifiers)) {
                        continue;// Don't process static fields of object instances, or instance fields of classes
                    }
                    if (!bypassTransient && Modifier.isTransient(fieldModifiers)) {
                        continue;// Don't process transient fields if configured so
                    }
                    if (!field.isAccessible()) {
                        field.setAccessible(true);// Enforces field access if needed
                    }

                    // --- Applies annotations ---
                    Object value;
                    try {
                        value = field.get(object);
                    } catch (IllegalAccessException e) {// Unexpected: setAccessible is called if needed
                        throw new ReflectionException("Unable to parse the field " + field, e);
                    }
                    // Checks that the value is conform to an eventual @SpecSometing annotation
                    AnnotationUtils.checkField(field, value);
                    // 自定义路径
                    List<String> path = AnnotationUtils.getPath(field);
                    // 该字段获取到的值为 null
                    if (value == null) {
                        destination.set(path, null);
                        continue;
                    }

                    // 内置转换器
                    if (innerConverter != null) {
                        Converter<Object, Object> ic = innerConverter.getConverter(field, object);
                        ConvertResult result = (ConvertResult) ic.convertFromField(value);
                        if (result instanceof ConvertResult.Success) {
                            destination.set(path, ((ConvertResult.Success) result).getValue());
                            continue;
                        } else if (result instanceof ConvertResult.Failure) {
                            TabooLib.warning("InnerConverter failed for field " + field + ": " + ((ConvertResult.Failure) result).getException().getMessage());
                            continue;
                        }
                    }

                    // 全局注册的转换器（优先于 @Conversion 注解）；字段声明类型未命中时按运行时类型回退查找（如 Any/Object 持有 UUID、Map 或自定义类型）
                    Converter<Object, Object> registryConverter = ConverterRegistry.INSTANCE.getConverter(field.getType());
                    if (registryConverter == null && value.getClass() != field.getType()) {
                        registryConverter = ConverterRegistry.INSTANCE.getConverter(value.getClass());
                    }
                    if (registryConverter != null) {
                        value = registryConverter.convertFromField(value);
                    }
                    // 自定义 @Converter（如果全局转换器未处理）
                    else {
                        Converter<Object, Object> converter = getConverter(field);
                        if (converter != null) {
                            value = converter.convertFromField(value);
                        }
                    }
                    // 运行时值为 Map 时直接转为 Config，避免反射拆解 Map 内部字段
                    if (value instanceof Map) {
                        if (visiting.containsKey(value)) {
                            continue;
                        }
                        value = ConfigSection.Companion.toNightConfig$basic_configuration(((Map<?, ?>) value), destination);
                    }
                    ConfigFormat<?> format = destination.configFormat();

                    // --- Writes the value to the configuration ---
                    if (value == null) {
                        destination.set(path, null);
                    } else {
                        Class<?> valueType = value.getClass();
                        if (Enum.class.isAssignableFrom(valueType)) {
                            // Enums must not be treated as objects to break down
                            // Note: isEnum() doesn't work with enum items that have a body
                            if (destination.configFormat().supportsType(Enum.class)) {
                                destination.set(path, value); // keep the enum value if supported
                            } else {
                                destination.set(path, value.toString()); // if not supported, serialize it
                            }
                        } else if (field.isAnnotationPresent(ForceBreakdown.class) || !format.supportsType(valueType)) {
                            if (visiting.containsKey(value)) {
                                continue;
                            }
                            // We have to convert the value
                            Config converted = destination.createSubConfig();
                            convertToConfig(value, valueType, converted, visiting, depth + 1);
                            destination.set(path, converted);
                        } else if (value instanceof Collection) {
                            Collection<?> src = (Collection<?>) value;
                            if (visiting.put(src, Boolean.TRUE) != null) {
                                continue;
                            }
                            try {
                                if (isPlainCollection(src, format)) {
                                    // Everything is supported and needs no converter, no copy needed
                                    destination.set(path, src);
                                } else {
                                    // List of complex/mixed/converter-backed elements
                                    Collection<Object> dst = new ArrayList<>(src.size());
                                    convertObjectsToConfigs(src, dst, destination, visiting, depth + 1);
                                    destination.set(path, dst);
                                }
                            } finally {
                                visiting.remove(src);
                            }
                        } else {
                            // Simple value
                            destination.set(path, value);
                        }
                    }
                }
                clazz = clazz.getSuperclass();
            }
        } finally {
            if (object != null) {
                visiting.remove(object);
            }
        }
    }

    /**
     * Converts a Config to an Object. The {@link #bypassTransient} and {@link #bypassFinal}
     * settings apply.
     */
    private void convertToObject(UnmodifiableConfig config, Object object, Class<?> clazz) {
        // This loop walks through the class hierarchy, see clazz = clazz.getSuperclass(); at the end
        while (clazz != Object.class) {
            // 获取内置转换器
            InnerConverter innerConverter = getInnerConverter(clazz);
            // This loop walks through the fields of the class
            for (Field field : clazz.getDeclaredFields()) {
                // --- Checks modifiers ---
                if (field.isSynthetic()) {
                    continue;// Skip compiler-generated synthetic fields such as inner class this$0
                }
                final int fieldModifiers = field.getModifiers();
                if (object != null ? Modifier.isStatic(fieldModifiers) : !Modifier.isStatic(fieldModifiers)) {
                    continue;// Don't process static fields of object instances, or instance fields of classes
                }
                if (bypassFinal || !Modifier.isFinal(fieldModifiers)) {
                    field.setAccessible(true);// Enforces field access if needed AND configured so
                } else {
                    continue;// Don't process final fields if configured so
                }
                if (!bypassTransient && Modifier.isTransient(fieldModifiers)) {
                    continue;// Don't process transient fields if configured so
                }

                // --- Applies annotations ---
                List<String> path = AnnotationUtils.getPath(field);
                Object value = config.get(path);
                // 配置文件中不存在该字段
                if (value == null) {
                    continue;
                }

                // 内置转换器
                if (innerConverter != null) {
                    Converter<Object, Object> ic = innerConverter.getConverter(field, new ConfigSection((Config) config, "", null));
                    ConvertResult result = (ConvertResult) ic.convertToField(value);
                    if (result instanceof ConvertResult.Success) {
                        UnsafeAccess.INSTANCE.put(object, field, ((ConvertResult.Success) result).getValue());
                        continue;
                    } else if (result instanceof ConvertResult.Failure) {
                        TabooLib.warning("InnerConverter failed for field " + field + ": " + ((ConvertResult.Failure) result).getException().getMessage());
                        continue;
                    }
                }

                // 全局注册的转换器（优先于 @Conversion 注解）
                Converter<Object, Object> registryConverter = ConverterRegistry.INSTANCE.getConverter(field.getType());
                if (registryConverter != null) {
                    value = registryConverter.convertToField(ConfigSection.Companion.unwrap(value));
                }
                // 自定义 @Converter（如果全局转换器未处理）
                else {
                    Converter<Object, Object> converter = getConverter(field);
                    if (converter != null) {
                        value = converter.convertToField(ConfigSection.Companion.unwrap(value));
                    }
                }
                // 转换后的值为 null
                if (value == null) {
                    continue;
                }

                // --- Writes the value to the object's field, converting it if needed ---
                Class<?> fieldType = field.getType();
                try {
                    if (value instanceof UnmodifiableConfig && !(fieldType.isAssignableFrom(value.getClass()))) {
                        // --- Read as a sub-object ---
                        final UnmodifiableConfig cfg = (UnmodifiableConfig) value;
                        // Gets or creates the field and convert it (if null OR not preserved)
                        Object fieldValue = field.get(object);
                        if (fieldValue == null) {
                            fieldValue = createInstance(fieldType);
                            field.set(object, fieldValue);
                            convertToObject(cfg, fieldValue, field.getType());
                        } else if (!AnnotationUtils.mustPreserve(field, clazz)) {
                            convertToObject(cfg, fieldValue, field.getType());
                        }
                    } else if (value instanceof Collection && Collection.class.isAssignableFrom(fieldType)) {
                        // --- Reads as a collection, maybe a list of objects with conversion ---
                        final Collection<?> src = (Collection<?>) value;
                        final Class<?> srcBottomType = bottomElementType(src);

                        final ParameterizedType genericType = (ParameterizedType) field.getGenericType();
                        final List<Class<?>> dstTypes = elementTypes(genericType);
                        final Class<?> dstBottomType = dstTypes.get(dstTypes.size() - 1);

                        if (srcBottomType == null || dstBottomType == null || dstBottomType.isAssignableFrom(srcBottomType)) {
                            // Simple list, no conversion needed
                            AnnotationUtils.checkField(field, value);
                            field.set(object, value);
                        } else {
                            // List of objects => the bottom elements need conversion
                            // Uses the current field value if there is one, or create a new list
                            Collection<Object> dst = (Collection<Object>) field.get(object);
                            if (dst == null) {
                                if (fieldType == ArrayList.class || fieldType.isInterface() || Modifier.isAbstract(fieldType.getModifiers())) {
                                    dst = new ArrayList<>(src.size());// allocates the right size
                                } else {
                                    dst = (Collection<Object>) createInstance(fieldType);
                                }
                                field.set(object, dst);
                            }
                            // Converts the elements of the list
                            convertConfigsToObject(src, dst, dstTypes, 0);
                            // Applies the checks
                            AnnotationUtils.checkField(field, dst);
                        }
                    } else {
                        // --- Read as a plain value ---
                        if (value == null && AnnotationUtils.mustPreserve(field, clazz)) {
                            AnnotationUtils.checkField(field, field.get(object));
                        } else {
                            AnnotationUtils.checkField(field, value);
                            if (field.getType().isEnum()) {
                                Class<? extends Enum> enumType = (Class<? extends Enum>) field.getType();
                                SpecEnum specEnum = field.getAnnotation(SpecEnum.class);
                                EnumGetMethod method = (specEnum == null) ? EnumGetMethod.NAME_IGNORECASE : specEnum.method();
                                field.set(object, method.get(value, enumType));
                            } else {
                                field.set(object, value);
                            }
                        }
                    }
                } catch (ReflectiveOperationException ex) {
                    throw new ReflectionException("Unable to work with field " + field, ex);
                }
            }
            clazz = clazz.getSuperclass();
        }
    }

    /**
     * Gets the type of the "bottom element" of a list.
     * For instance, for {@code LinkedList<List<List<Supplier<String>>>>}
     * this method returns the class {@code Supplier}.
     *
     * @param genericType the generic list type
     * @return the type of the elements of the most nested list
     */
    private Class<?> bottomElementType(ParameterizedType genericType) {
        if (genericType != null && genericType.getActualTypeArguments().length > 0) {
            Type parameter = genericType.getActualTypeArguments()[0];
            if (parameter instanceof ParameterizedType) {
                ParameterizedType genericParameter = (ParameterizedType) parameter;
                Class<?> paramClass = (Class<?>) genericParameter.getRawType();
                if (paramClass.isAssignableFrom(Collection.class)) {
                    return bottomElementType(genericParameter);
                } else {
                    return paramClass;
                }
            }
            if ((parameter instanceof Class)) {
                return (Class<?>) parameter;
            }
        }
        return null;
    }

    private void detectElementTypes(ParameterizedType genericType, List<Class<?>> storage) {
        if (genericType != null && genericType.getActualTypeArguments().length > 0) {
            Type parameter = genericType.getActualTypeArguments()[0];
            if (parameter instanceof ParameterizedType) {
                ParameterizedType genericParameter = (ParameterizedType) parameter;
                Class<?> paramClass = (Class<?>) genericParameter.getRawType();
                storage.add(paramClass);
                if (Collection.class.isAssignableFrom(paramClass)) {
                    detectElementTypes(genericParameter, storage);
                }
            } else if ((parameter instanceof Class)) {
                storage.add((Class<?>) parameter);
            }
        }
    }

    /**
     * Returns a list of the generic parameters of a list.
     * For instance, for {@code LinkedList<List<Collection<Supplier<String>>>>}
     * this method returns a list containing {@code [Collection.class, Supplier.class]}.
     *
     * @param genericType the list generic type
     * @return a list of the types of the list's elements
     */
    private List<Class<?>> elementTypes(ParameterizedType genericType) {
        List<Class<?>> storage = new ArrayList<>();
        detectElementTypes(genericType, storage);
        return storage;
    }

    /**
     * Gets the type of the "bottom element" of a collection.
     * For instance, for a list {@code [["string"], ["another string"]]}
     * this method returns the class {@code String}.
     *
     * @param list the list object
     * @return the type of the elements of the most nested list
     */
    private Class<?> bottomElementType(Collection<?> list) {
        for (Object elem : list) {
            if (elem instanceof Collection) {
                return bottomElementType((Collection<?>) elem);
            } else if (elem != null) {
                return elem.getClass();
            }
        }
        return null;
    }

    /**
     * Converts a collection of configurations to a collection of objects of the type dstBottomType.
     *
     * @param src             the collection of configs, may be nested, source
     * @param dst             the collection of objects, destination
     * @param dstElementTypes the type of lists and objects in dst
     */
    private void convertConfigsToObject(Collection<?> src, Collection<Object> dst, List<Class<?>> dstElementTypes, int currentLevel) {
        final Class<?> currentType = dstElementTypes.get(currentLevel);
        for (Object elem : src) {
            if (elem == null) {
                dst.add(null);
            } else if (elem instanceof Collection) {
                final Collection<?> subSrc = (Collection<?>) elem;
                final Collection<Object> subDst;

                if (currentType == ArrayList.class
                        || currentType.isInterface()
                        || Modifier.isAbstract(currentType.getModifiers())) {

                    subDst = new ArrayList<>();
                } else {
                    subDst = (Collection<Object>) createInstance(currentType);
                }
                convertConfigsToObject(subSrc, subDst, dstElementTypes, currentLevel + 1);
                dst.add(subDst);
            } else if (elem instanceof UnmodifiableConfig) {
                Object elementObj = createInstance(currentType);
                convertToObject((UnmodifiableConfig) elem, elementObj, currentType);
                dst.add(elementObj);
            } else {
                String elemType = elem.getClass().toString();
                throw new InvalidValueException("Unexpected element of type " + elemType + " in collection of objects");
            }
        }
    }

    /**
     * Converts a collection of objects of the type srcBottomType to a collection of configurations.
     *
     * @param src           the collection of objects, may be nested, source
     * @param srcBottomType the type of objects
     * @param dst           the collection of configs, destination
     * @param parentConfig  the parent configuration, used to create the new configs to put in dst
     */
    private boolean isPlainCollection(Collection<?> src, ConfigFormat<?> format) {
        return isPlainCollection(src, format, new IdentityHashMap<>());
    }

    private boolean isPlainCollection(Collection<?> src, ConfigFormat<?> format, IdentityHashMap<Object, Boolean> seen) {
        for (Object elem : src) {
            if (elem == null) {
                continue;
            }
            if (elem instanceof Collection) {
                if (seen.put(elem, Boolean.TRUE) != null) {
                    return false;
                }
                try {
                    if (!isPlainCollection((Collection<?>) elem, format, seen)) {
                        return false;
                    }
                } finally {
                    seen.remove(elem);
                }
            } else {
                Class<?> elemType = elem.getClass();
                if (!format.supportsType(elemType) || ConverterRegistry.INSTANCE.getConverter(elemType) != null) {
                    return false;
                }
            }
        }
        return true;
    }

    private void convertObjectsToConfigs(Collection<?> src, Collection<Object> dst, Config parentConfig, IdentityHashMap<Object, Boolean> visiting, int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalStateException("ObjectConverter exceeded maximum nesting depth (" + MAX_DEPTH + ") while converting collection");
        }
        ConfigFormat<?> format = parentConfig.configFormat();
        for (Object elem : src) {
            if (elem == null) {
                dst.add(null);
            } else if (elem instanceof Collection) {
                if (visiting.put(elem, Boolean.TRUE) != null) {
                    continue;
                }
                try {
                    ArrayList<Object> subList = new ArrayList<>();
                    convertObjectsToConfigs((Collection<?>) elem, subList, parentConfig, visiting, depth + 1);
                    subList.trimToSize();
                    dst.add(subList);
                } finally {
                    visiting.remove(elem);
                }
            } else {
                Converter<Object, Object> converter = ConverterRegistry.INSTANCE.getConverter(elem.getClass());
                if (converter != null) {
                    Object converted = converter.convertFromField(elem);
                    if (converted instanceof Map) {
                        if (visiting.containsKey(converted)) {
                            continue;
                        }
                        dst.add(ConfigSection.Companion.toNightConfig$basic_configuration((Map<?, ?>) converted, parentConfig));
                    } else {
                        dst.add(converted);
                    }
                } else if (elem instanceof Map) {
                    if (visiting.containsKey(elem)) {
                        continue;
                    }
                    dst.add(ConfigSection.Companion.toNightConfig$basic_configuration((Map<?, ?>) elem, parentConfig));
                } else if (Enum.class.isAssignableFrom(elem.getClass())) {
                    dst.add(format.supportsType(Enum.class) ? elem : elem.toString());
                } else if (format.supportsType(elem.getClass())) {
                    dst.add(elem);
                } else {
                    if (visiting.containsKey(elem)) {
                        continue;
                    }
                    Config elementConfig = parentConfig.createSubConfig();
                    convertToConfig(elem, elem.getClass(), elementConfig, visiting, depth + 1);
                    dst.add(elementConfig);
                }
            }
        }
    }

    /**
     * Creates a generic instance of the specified class, using its constructor that requires no
     * argument.
     *
     * @param tClass the class to create an instance of
     * @param <T>    the class's type
     * @return a new instance of the class
     * @throws ReflectionException if the class doesn't have a constructor without arguments, or if
     *                             the constructor cannot be accessed, or for another reason.
     */
    private <T> T createInstance(Class<T> tClass) {
        try {
            if (ignoreConstructor) {
                return (T) Reflex.Companion.unsafeInstance(tClass);
            }
            Constructor<T> ctor = tClass.getDeclaredConstructor(); // constructor without params
            if (!ctor.isAccessible()) {
                ctor.setAccessible(true); // forces the constructor to be accessible
            }
            return ctor.newInstance(); // calls the constructor
        } catch (ReflectiveOperationException ex) {
            throw new ReflectionException("Unable to create an instance of " + tClass, ex);
        }
    }

    /**
     * 获取字段的转换器
     */
    private Converter getConverter(Field field) {
        return AnnotationUtils.getConverter(field);
    }

    /**
     * 获取内置转换器
     */
    private InnerConverter getInnerConverter(Class<?> type) {
        if (innerConverterCache.containsKey(type)) {
            return innerConverterCache.get(type);
        }
        InnerConverter resolved = resolveInnerConverter(type);
        innerConverterCache.put(type, resolved);
        return resolved;
    }

    private InnerConverter resolveInnerConverter(Class<?> type) {
        ReflexClass reflexClass = ReflexClass.Companion.of(type, true);
        ClassMethod toField = null;
        ClassMethod fromField = null;
        for (ClassMethod method : reflexClass.getStructure().getMethods()) {
            String name = method.getName();
            if (toField == null && name.equals("toField")) {
                toField = method;
            } else if (fromField == null && name.equals("fromField")) {
                fromField = method;
            }
            if (toField != null && fromField != null) {
                break;
            }
        }
        if (toField == null && fromField == null) {
            return null;
        }
        if (toField != null && toField.getResult().getInstance() != ConvertResult.class) {
            throw new IllegalStateException("InnerConverter method must return ConvertResult");
        }
        if (fromField != null && fromField.getResult().getInstance() != ConvertResult.class) {
            throw new IllegalStateException("InnerConverter method must return ConvertResult");
        }
        if ((toField == null && fromField != null) || (toField != null && fromField == null)) {
            throw new IllegalStateException("InnerConverter method must have two methods toField and fromField");
        }
        return new InnerConverter(toField, fromField);
    }
}
