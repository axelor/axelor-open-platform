/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.axelor.db.annotations.VirtualColumn;
import com.axelor.db.mapper.Mapper;
import com.axelor.db.mapper.Property;
import com.axelor.test.db.Contact;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class MapperComputeDependenciesTest {

  public static class Parent {
    private String firstName;
    private String lastName;
    private String fullName;

    public String getFirstName() {
      return firstName;
    }

    public void setFirstName(String firstName) {
      this.firstName = firstName;
    }

    public String getLastName() {
      return lastName;
    }

    public void setLastName(String lastName) {
      this.lastName = lastName;
    }

    @VirtualColumn
    public String getFullName() {
      return computeFullName();
    }

    protected String computeFullName() {
      return firstName + " " + lastName;
    }
  }

  // Inherits the compute method of its parent
  public static class Child extends Parent {
    private String nickName;

    public String getNickName() {
      return nickName;
    }

    public void setNickName(String nickName) {
      this.nickName = nickName;
    }
  }

  // Overrides the compute method of its parent
  public static class GrandChild extends Child {
    @Override
    protected String computeFullName() {
      return getNickName();
    }
  }

  @Test
  void resolvesDependenciesOfInheritedComputeMethods() {
    assertEquals(Set.of("firstName", "lastName"), dependencies(Mapper.of(Parent.class)));
    assertEquals(Set.of("firstName", "lastName"), dependencies(Mapper.of(Child.class)));
    // `getNickName()` is a method call, not a direct field access
    assertEquals(Set.of(), dependencies(Mapper.of(GrandChild.class)));
  }

  @Test
  void returnsEmptyDependenciesOfNonComputedProperties() {
    final Mapper mapper = Mapper.of(Contact.class);
    assertEquals(Set.of(), mapper.getComputeDependencies(mapper.getProperty("firstName")));
  }

  @Test
  void supportsConcurrentFirstAccess() throws Exception {
    final int threads = 16;
    final ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < 200; round++) {
        // A fresh mapper, as on the first requests after startup
        final Mapper mapper = newMapper(Contact.class);
        final List<Property> properties = List.of(mapper.getProperties());
        final CountDownLatch start = new CountDownLatch(1);
        final List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
          futures.add(
              executor.submit(
                  () -> {
                    final List<Property> shuffled = new ArrayList<>(properties);
                    Collections.shuffle(shuffled);
                    start.await();
                    for (Property property : shuffled) {
                      mapper.getComputeDependencies(property);
                    }
                    return null;
                  }));
        }
        start.countDown();
        for (Future<?> future : futures) {
          future.get(30, TimeUnit.SECONDS);
        }
        assertTrue(
            mapper
                .getComputeDependencies(mapper.getProperty("fullName"))
                .containsAll(Set.of("firstName", "lastName", "title")));
      }
    } finally {
      executor.shutdownNow();
    }
  }

  private static Set<String> dependencies(Mapper mapper) {
    return mapper.getComputeDependencies(mapper.getProperty("fullName"));
  }

  // Bypass the mapper cache to get a mapper with uncomputed dependencies
  private static Mapper newMapper(Class<?> beanClass) throws Exception {
    final Constructor<Mapper> constructor = Mapper.class.getDeclaredConstructor(Class.class);
    constructor.setAccessible(true);
    return constructor.newInstance(beanClass);
  }
}
