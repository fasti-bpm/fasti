/*
 * SPDX-License-Identifier: Apache-2.0
 * Copyright Fasti BPM contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.fasti.engine.identity;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import org.camunda.bpm.engine.IdentityService;
import org.camunda.bpm.engine.ProcessEngine;
import org.camunda.bpm.engine.ProcessEngineException;
import org.camunda.bpm.engine.identity.User;
import org.camunda.bpm.engine.impl.identity.Authentication;

/**
 * The id the identity service stores for a user id that came from outside (a claim of a token,
 * a login name), so that every way of signing in gives a user the same id.
 * <p>
 * An identity store that compares ids without regard to case (LDAP, a database with a
 * case-insensitive collation) finds {@code alice} for {@code Alice}. Checks that compare user
 * ids, such as the four-eyes rule or the assignee of a task, would otherwise treat the two
 * spellings as two people. Password logins have always used the stored id; this gives tokens
 * and single sign-on the same.
 * <p>
 * A user the identity service does not know (single sign-on users need not exist in the
 * database) keeps the id as given, as does a name that matches more than one user. If the
 * identity store fails, the exception is passed on: the request must not go on under an id the
 * store did not confirm. Results are cached for {@link #TIME_TO_LIVE_MILLIS} per engine, so that
 * a request with a token does not query the identity store each time; changes of users made
 * through the engine ({@link IdentityChanges}) drop them at once.
 * <p>
 * The lookup goes through the identity provider of the engine, like every other query of the
 * request. Where that provider answers from the token itself (the OAuth2 identity provider of the
 * Spring Boot starter, on by default with single sign-on), the token is the identity store and
 * the id stays the claim: groups, tenants and the web applications find the user under that id.
 */
public final class CanonicalUserIds {

  public static final long TIME_TO_LIVE_MILLIS = 60_000;
  static final int MAX_ENTRIES_PER_ENGINE = 10_000;

  /** Per identity service, so that engines (and test engines) never share entries. */
  private static final Map<IdentityService, Map<String, Entry>> CACHES =
      Collections.synchronizedMap(new WeakHashMap<>());
  /** Counts {@link #clear()}: a lookup that started before a clear does not fill the cache. */
  private static final AtomicLong GENERATION = new AtomicLong();

  private CanonicalUserIds() {
  }

  /**
   * The stored id of the user, or the id itself; {@code null} stays {@code null}.
   *
   * @throws RuntimeException if the identity store fails
   */
  public static String of(ProcessEngine engine, String userId) {
    return engine == null ? userId : of(engine.getIdentityService(), userId);
  }

  /**
   * The stored id of the user, or the id itself; {@code null} stays {@code null}.
   *
   * @throws RuntimeException if the identity store fails
   */
  public static String of(IdentityService identityService, String userId) {
    if (identityService == null || userId == null || userId.isEmpty()) {
      return userId;
    }
    Map<String, Entry> cache = CACHES.computeIfAbsent(identityService, key -> new ConcurrentHashMap<>());
    long now = System.nanoTime();
    Entry cached = cache.get(userId);
    long identityGeneration = IdentityChanges.generation(identityService);
    if (cached != null && now - cached.created < TIME_TO_LIVE_MILLIS * 1_000_000L
        && cached.identityGeneration == identityGeneration) {
      return cached.userId;
    }
    long generation = GENERATION.get();
    String canonical = lookup(identityService, userId);
    if (cache.size() >= MAX_ENTRIES_PER_ENGINE) {
      cache.clear();
    }
    cache.put(userId, new Entry(canonical, now, identityGeneration));
    if (GENERATION.get() != generation) {
      // identities changed while the store was read: the result may already be out of date
      cache.remove(userId);
    }
    return canonical;
  }

  /** Forgets all cached ids, for example after users were created, renamed or deleted. */
  public static void clear() {
    GENERATION.incrementAndGet();
    synchronized (CACHES) {
      CACHES.values().forEach(Map::clear);
    }
  }

  /**
   * Queries the user without the identity of the current request, as a password login does:
   * a user who may not read other users still gets the stored id.
   */
  static String lookup(IdentityService identityService, String userId) {
    Authentication current = identityService.getCurrentAuthentication();
    if (current != null) {
      identityService.clearAuthentication();
    }
    try {
      User user = identityService.createUserQuery().userId(userId).singleResult();
      return user != null && user.getId() != null && !user.getId().isEmpty() ? user.getId() : userId;
    } catch (ProcessEngineException e) {
      if (isAmbiguous(e)) {
        // more than one user for the id (a custom identity provider): no stored id to choose
        return userId;
      }
      throw e;
    } finally {
      if (current != null) {
        identityService.setAuthentication(current);
      }
    }
  }

  /** Whether a user query failed because the id matched more than one user. */
  public static boolean isAmbiguous(ProcessEngineException e) {
    String message = e.getMessage();
    return message != null && message.contains("Query return") && message.contains("results instead of max 1");
  }

  private record Entry(String userId, long created, long identityGeneration) {
  }
}
