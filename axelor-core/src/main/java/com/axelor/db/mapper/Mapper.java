/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.db.mapper;

import com.axelor.common.ResourceUtils;
import com.axelor.db.EntityHelper;
import com.axelor.db.annotations.NameColumn;
import com.axelor.db.annotations.Sequence;
import com.axelor.meta.db.MetaJsonRecord;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.google.common.base.Preconditions;
import java.beans.BeanInfo;
import java.beans.IntrospectionException;
import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * This class can be used to map params to Java bean using reflection. It also provides convenient
 * methods to get/set values to a bean instance.
 */
public class Mapper {

  private static final LoadingCache<Class<?>, Mapper> MAPPER_CACHE =
      Caffeine.newBuilder().maximumSize(1000).weakKeys().build(Mapper::new);

  private static final Cache<Method, Annotation[]> ANNOTATION_CACHE =
      Caffeine.newBuilder().maximumSize(1000).weakKeys().build();

  private static final Object[] NULL_ARGUMENTS = {};

  private static final String PREFIX_COMPUTE = "compute";
  private static final String PREFIX_SET = "set";

  private Map<String, Method> getters = new HashMap<>(); // field -> getter
  private Map<String, Method> setters = new HashMap<>(); // field -> setter
  private Map<String, String> methods = new HashMap<>(); // getter/setter/compute -> field

  private Map<String, Class<?>> types = new HashMap<>();
  private Map<String, Property> fields = new HashMap<>();

  private volatile Map<String, Set<String>> computeDependencies;

  private Set<Property> sequenceFields = new HashSet<>();

  private Property nameField;

  private Class<?> beanClass;

  private Mapper(Class<?> beanClass) {
    Objects.requireNonNull(beanClass);
    this.beanClass = beanClass;
    try {
      BeanInfo info = Introspector.getBeanInfo(beanClass, Object.class);
      for (PropertyDescriptor descriptor : info.getPropertyDescriptors()) {
        String name = descriptor.getName();
        // Skip descriptors with no backing field.
        if (getField(beanClass, name) == null) {
          continue;
        }
        Method getter = descriptor.getReadMethod();
        Method setter = descriptor.getWriteMethod();
        Class<?> type = descriptor.getPropertyType();

        if (getter != null) {
          getters.put(name, getter);
          methods.put(getter.getName(), name);
          try {
            Property property =
                new Property(
                    beanClass,
                    name,
                    type,
                    getter.getGenericReturnType(),
                    getAnnotations(name, getter));
            fields.put(name, property);
            if (property.isSequence()) {
              sequenceFields.add(property);
            }
            if (property.isVirtual()) {
              final Method compute =
                  getMethod(
                      beanClass,
                      PREFIX_COMPUTE + name.substring(0, 1).toUpperCase() + name.substring(1));
              if (compute != null) {
                methods.put(compute.getName(), name);
              }
            }
          } catch (Exception e) {
            continue;
          }
        }
        if (setter == null) {
          setter =
              getMethod(
                  beanClass,
                  PREFIX_SET + name.substring(0, 1).toUpperCase() + name.substring(1),
                  type);
        }
        if (setter != null) {
          setter.setAccessible(true);
          setters.put(name, setter);
          methods.put(setter.getName(), name);
        }
        types.put(name, type);
      }
    } catch (IntrospectionException e) {
      // ignore
    }
  }

  private Annotation[] getAnnotations(String name, Method method) {
    Annotation[] found = ANNOTATION_CACHE.getIfPresent(method);
    if (found != null) {
      return found;
    }

    final List<Annotation> all = new ArrayList<>();
    try {
      final Field field = getField(beanClass, name);
      for (Annotation a : field.getAnnotations()) {
        all.add(a);
      }
    } catch (Exception e) {
    }

    for (Annotation a : method.getAnnotations()) {
      all.add(a);
    }

    found = all.toArray(new Annotation[] {});
    ANNOTATION_CACHE.put(method, found);

    return found;
  }

  private Field getField(Class<?> klass, String name) {
    if (klass == null) return null;
    try {
      return klass.getDeclaredField(name);
    } catch (NoSuchFieldException e) {
      return getField(klass.getSuperclass(), name);
    }
  }

  private Method getMethod(Class<?> klass, String name, Class<?>... parameterTypes) {
    if (klass == null) return null;
    try {
      return klass.getDeclaredMethod(name, parameterTypes);
    } catch (NoSuchMethodException e) {
      return getMethod(klass.getSuperclass(), name, parameterTypes);
    }
  }

  /**
   * Create a {@link Mapper} for the given Java Bean class by introspecting all it's properties.
   *
   * <p>If the {@link Mapper} class has been previously created for the given class, then the {@link
   * Mapper} class is retrieved from the cache.
   *
   * @param klass the bean class
   * @return an instance of {@link Mapper} for the given class.
   */
  public static Mapper of(Class<?> klass) {
    try {
      return MAPPER_CACHE.get(klass);
    } catch (CompletionException e) {
      throw new RuntimeException(e);
    }
  }

  /**
   * Get all the properties.
   *
   * @return an array of {@link Property}
   */
  public Property[] getProperties() {
    return fields.values().toArray(new Property[] {});
  }

  /**
   * Get the {@link Property} of the given name.
   *
   * @param name name of the property
   * @return a Property or null if property doesn't exist.
   */
  public Property getProperty(String name) {
    return fields.get(name);
  }

  /**
   * Get the {@link Property} or {@link JsonProperty} of the given name if it exists.
   *
   * @param bean the bean
   * @param name name of the property
   * @return a Property or null if property doesn't exist.
   */
  public Property getProperty(Object bean, String name) {
    return Optional.ofNullable(getProperty(name))
        .orElseGet(
            () ->
                bean instanceof MetaJsonRecord metaJsonRecord
                    ? JsonProperty.of(metaJsonRecord.getJsonModel(), name)
                    : JsonProperty.of(EntityHelper.getEntityClass(bean), name));
  }

  /**
   * Get {@link Property} by it's getter, setter or compute method.
   *
   * @param method the getter, setter or compute method
   * @return the property associated with the method
   */
  public Property getProperty(Method method) {
    Objects.requireNonNull(method);
    return getProperty(methods.get(method.getName()));
  }

  /**
   * Get the property of the name field.
   *
   * <p>A name field annotated with {@link NameColumn} or a field with name <code>name</code> is
   * considered name field.
   *
   * @return a property
   */
  public Property getNameField() {
    if (nameField != null) {
      return nameField;
    }
    for (Property property : fields.values()) {
      if (property.isNameColumn()) {
        return nameField = property;
      }
    }
    return nameField = getProperty("name");
  }

  /**
   * Get all the {@link Sequence} fields.
   *
   * @return copy of the original set of fields.
   */
  public Property[] getSequenceFields() {
    return sequenceFields.toArray(new Property[] {});
  }

  /**
   * Find the fields directly accessed by the compute method of the given computed property.
   *
   * @param property the computed property
   * @return set of fields accessed by computed property
   */
  public Set<String> getComputeDependencies(Property property) {
    Objects.requireNonNull(property);
    return getAllComputeDependencies().getOrDefault(property.getName(), Collections.emptySet());
  }

  /**
   * Get the fields accessed by the compute methods of this class, including the inherited ones.
   *
   * <p>The map is shared by concurrent requests, so it is built once and never modified. Building
   * it more than once in a race is harmless, as it always gives the same result.
   */
  private Map<String, Set<String>> getAllComputeDependencies() {
    Map<String, Set<String>> dependencies = computeDependencies;
    if (dependencies == null) {
      final Map<String, Set<String>> all = new HashMap<>();
      // Compute methods of this class take precedence over the ones they override
      Optional.ofNullable(beanClass.getSuperclass())
          .map(Mapper::of)
          .map(Mapper::getAllComputeDependencies)
          .ifPresent(all::putAll);
      all.putAll(findComputeDependencies());
      computeDependencies = dependencies = Map.copyOf(all);
    }
    return dependencies;
  }

  private Map<String, Set<String>> findComputeDependencies() {
    final String className = beanClass.getName().replace('.', '/');
    final ClassReader reader;
    try (InputStream stream = ResourceUtils.getResourceStream(className + ".class")) {
      reader = new ClassReader(stream);
    } catch (IOException e) {
      return Map.of();
    }

    final ClassNode node = new ClassNode();
    reader.accept(node, 0);

    return ((List<?>) node.methods)
        .stream()
            .map(MethodNode.class::cast)
            .filter(m -> Modifier.isProtected(m.access))
            .filter(m -> m.name.startsWith(PREFIX_COMPUTE))
            .filter(m -> methods.containsKey(m.name))
            .collect(
                Collectors.toMap(
                    m -> methods.get(m.name),
                    m ->
                        Arrays.stream(m.instructions.toArray())
                            .filter(n -> n.getOpcode() == Opcodes.GETFIELD)
                            .filter(FieldInsnNode.class::isInstance)
                            .map(FieldInsnNode.class::cast)
                            .filter(n -> !n.name.equals(methods.get(m.name)))
                            .map(n -> n.name)
                            .collect(Collectors.toUnmodifiableSet())));
  }

  /**
   * Get the bean class this mapper operates on.
   *
   * @return the bean class
   */
  public Class<?> getBeanClass() {
    return beanClass;
  }

  /**
   * Get the getter method of the given property.
   *
   * @param name name of the property
   * @return getter method or null if property is write-only
   */
  public Method getGetter(String name) {
    return getters.get(name);
  }

  /**
   * Get the setter method of the given property.
   *
   * @param name name of the property
   * @return setter method or null if property is read-only
   */
  public Method getSetter(String name) {
    return setters.get(name);
  }

  /**
   * Get the value of given property from the given bean. It returns <code>null</code> if property
   * doesn't exist.
   *
   * @param bean the bean
   * @param name name of the property
   * @return property value
   */
  public Object get(Object bean, String name) {
    Objects.requireNonNull(bean);
    Objects.requireNonNull(name);
    Preconditions.checkArgument(beanClass.isInstance(bean));
    Preconditions.checkArgument(!name.trim().equals(""));
    try {
      return getters.get((String) name).invoke(bean, NULL_ARGUMENTS);
    } catch (Exception e) {
      return null;
    }
  }

  /**
   * Set the property of the given bean with the provided value.
   *
   * @param bean the bean
   * @param name name of the property
   * @param value value for the property
   * @return old value of the property
   */
  public Object set(Object bean, String name, Object value) {
    Objects.requireNonNull(bean);
    Objects.requireNonNull(name);
    Preconditions.checkArgument(beanClass.isInstance(bean));
    Preconditions.checkArgument(!name.trim().equals(""));

    final Method method = setters.get(name);
    if (method == null) {
      throw new IllegalArgumentException(
          "The bean of type: " + beanClass.getName() + " has no property called: " + name);
    }

    final Object oldValue = get(bean, name);
    final Class<?> actualType = method.getParameterTypes()[0];
    final Type genericType = method.getGenericParameterTypes()[0];
    final Annotation[] annotations = getAnnotations(name, method);
    try {
      method.invoke(bean, Adapter.adapt(value, actualType, genericType, annotations));
    } catch (Exception e) {
      throw new IllegalArgumentException(e);
    }
    return oldValue;
  }

  /**
   * Create an object of the given class mapping the given value map to its properties.
   *
   * @param <T> type of the bean
   * @param klass class of the bean
   * @param values value map
   * @return an instance of the given class
   */
  public static <T> T toBean(Class<T> klass, Map<String, Object> values) {
    final T bean;
    try {
      bean = klass.getDeclaredConstructor().newInstance();
    } catch (Exception e) {
      throw new IllegalArgumentException(e);
    }
    if (values == null || values.isEmpty()) {
      return bean;
    }
    final Mapper mapper = Mapper.of(klass);
    Map<Boolean, List<Map.Entry<String, Object>>> partitioned =
        values.entrySet().stream()
            .filter(e -> mapper.setters.containsKey(e.getKey()))
            .collect(
                Collectors.partitioningBy(
                    e -> {
                      Property prop = mapper.getProperty(e.getKey());
                      return prop != null && prop.isVirtual();
                    }));
    partitioned
        .getOrDefault(false, List.of())
        .forEach(e -> mapper.set(bean, e.getKey(), e.getValue()));
    partitioned
        .getOrDefault(true, List.of())
        .forEach(e -> mapper.set(bean, e.getKey(), e.getValue()));
    return bean;
  }

  /**
   * Create a map from the given bean instance with property names are keys and their respective
   * values are map values.
   *
   * @param bean a bean instance
   * @return a map
   */
  public static Map<String, Object> toMap(Object bean) {
    if (bean == null) {
      return null;
    }
    final Map<String, Object> map = new HashMap<>();
    final Mapper mapper = Mapper.of(bean.getClass());
    for (Property p : mapper.getProperties()) {
      map.put(p.getName(), p.get(bean));
    }
    return map;
  }
}
