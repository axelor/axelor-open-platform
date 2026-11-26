/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.rpc;

import static com.axelor.common.StringUtils.isBlank;

import com.axelor.app.AppSettings;
import com.axelor.app.AvailableAppSettings;
import com.axelor.app.internal.AppFilter;
import com.axelor.auth.AuthSecurityException;
import com.axelor.auth.AuthSecurityWarner;
import com.axelor.auth.AuthService;
import com.axelor.auth.AuthUtils;
import com.axelor.auth.db.MFA;
import com.axelor.auth.db.User;
import com.axelor.auth.db.UserToken;
import com.axelor.common.Inflector;
import com.axelor.common.ObjectUtils;
import com.axelor.common.StringUtils;
import com.axelor.db.EntityHelper;
import com.axelor.db.JPA;
import com.axelor.db.JpaRepository;
import com.axelor.db.JpaSecurity;
import com.axelor.db.JpaSecurity.AccessType;
import com.axelor.db.Model;
import com.axelor.db.Query;
import com.axelor.db.QueryBinder;
import com.axelor.db.Repository;
import com.axelor.db.ValueEnum;
import com.axelor.db.annotations.Widget;
import com.axelor.db.hibernate.type.JsonFunction;
import com.axelor.db.mapper.Mapper;
import com.axelor.db.mapper.Property;
import com.axelor.db.mapper.PropertyType;
import com.axelor.dms.db.DMSFile;
import com.axelor.event.Event;
import com.axelor.event.NamedLiteral;
import com.axelor.events.PostRequest;
import com.axelor.events.PreRequest;
import com.axelor.events.RequestEvent;
import com.axelor.events.qualifiers.EntityTypes;
import com.axelor.file.temp.TempFiles;
import com.axelor.i18n.I18n;
import com.axelor.i18n.I18nBundle;
import com.axelor.i18n.L10n;
import com.axelor.inject.Beans;
import com.axelor.meta.MetaPermissions;
import com.axelor.meta.MetaStore;
import com.axelor.meta.db.MetaJsonRecord;
import com.axelor.meta.db.MetaTranslation;
import com.axelor.meta.schema.views.Selection;
import com.axelor.rpc.filter.Filter;
import com.axelor.rpc.filter.JPQLFilter;
import com.google.common.base.Joiner;
import com.google.common.base.Splitter;
import com.google.common.collect.Lists;
import com.google.common.primitives.Ints;
import com.google.common.primitives.Longs;
import com.google.inject.TypeLiteral;
import jakarta.annotation.Nullable;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import jakarta.persistence.EntityTransaction;
import jakarta.persistence.NoResultException;
import jakarta.persistence.OptimisticLockException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Objects;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.shiro.authz.UnauthorizedException;
import org.hibernate.StaleObjectStateException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** This class defines CRUD like interface. */
public class Resource<T extends Model> {

  private final Class<T> model;

  private final Provider<JpaSecurity> security;

  private final Logger LOG = LoggerFactory.getLogger(Resource.class);

  private final Event<PreRequest> preRequest;
  private final Event<PostRequest> postRequest;

  private static final Pattern NAME_PATTERN = Pattern.compile("[\\w\\.]+");

  private static final int MAX_IN_SIZE = 1000;

  private static final Set<String> USER_RESTRICTED_FIELDS =
      Set.of(
          "code",
          "group",
          "blocked",
          "activateOn",
          "expiresOn",
          "password",
          "passwordUpdatedOn",
          "roles",
          "permissions",
          "metaPermissions");

  private static JpaSecurity securityWarner;

  @Inject
  @SuppressWarnings("unchecked")
  public Resource(
      TypeLiteral<T> typeLiteral,
      Provider<JpaSecurity> security,
      Event<PreRequest> preRequest,
      Event<PostRequest> postRequest) {
    this.model = (Class<T>) typeLiteral.getRawType();
    this.security = security;
    this.preRequest = preRequest;
    this.postRequest = postRequest;
  }

  private static JpaSecurity getSecurityWarner() {
    if (securityWarner == null) {
      securityWarner =
          AppSettings.get()
                  .getBoolean(
                      AvailableAppSettings.APPLICATION_PERMISSION_DISABLE_RELATIONAL_FIELD, false)
              ? Beans.get(AuthSecurityWarner.class)
              : Beans.get(JpaSecurity.class);
    }
    return securityWarner;
  }

  /** Returns the resource class. */
  public Class<?> getModel() {
    return model;
  }

  private Long findId(Map<String, Object> values) {
    try {
      return Long.parseLong(values.get("id").toString());
    } catch (Exception e) {
    }
    return null;
  }

  private void firePreRequestEvent(String source, Request request) {
    preRequest
        .select(NamedLiteral.of(source), EntityTypes.type(model))
        .fire(new PreRequest(source, request));
  }

  private void firePostRequestEvent(String source, Request request, Response response) {
    postRequest
        .select(NamedLiteral.of(source), EntityTypes.type(model))
        .fire(new PostRequest(source, request, response));
  }

  private Request newRequest(Request from, Long... records) {

    Request request = new Request();
    request.setModel(model.getName());

    List<Object> items =
        Stream.of(records)
            .map(item -> Collections.singletonMap("id", item))
            .collect(Collectors.toList());

    request.setRecords(items);

    if (from != null) {
      request.setData(from.getData());
      request.setFields(from.getFields());
      if (items.isEmpty()) {
        request.setRecords(from.getRecords());
      }
    }

    return request;
  }

  public Response fields() {

    final Response response = new Response();
    final Repository<?> repository = JpaRepository.of(model);

    final Map<String, Object> meta = new HashMap<>();
    final List<Object> fields = new ArrayList<>();

    if (repository == null) {
      for (Property p : JPA.fields(model)) {
        fields.add(p.toMap());
      }
    } else {
      for (Property p : repository.fields()) {
        fields.add(p.toMap());
      }
    }

    meta.put("model", model.getName());
    meta.put("fields", fields);

    response.setData(meta);
    response.setStatus(Response.STATUS_SUCCESS);

    return response;
  }

  public static Response models(Request request) {

    Response response = new Response();

    List<String> data = new ArrayList<>();
    for (Class<?> type : JPA.models()) {
      data.add(type.getName());
    }

    Collections.sort(data);

    response.setData(List.copyOf(data));
    response.setStatus(Response.STATUS_SUCCESS);

    return response;
  }

  public Response perms() {
    Set<JpaSecurity.AccessType> perms = security.get().getAccessTypes(model);
    Response response = new Response();

    response.setData(perms);
    response.setStatus(Response.STATUS_SUCCESS);

    return response;
  }

  public Response perms(Long id) {
    Set<JpaSecurity.AccessType> perms = security.get().getAccessTypes(model, id);
    try {
      checkSpecialModel(model, new Long[] {id}, AccessType.READ);
    } catch (UnauthorizedException e) {
      perms = new HashSet<>();
    }

    Response response = new Response();

    response.setData(perms);
    response.setStatus(Response.STATUS_SUCCESS);

    return response;
  }

  public Response perms(String perm, Long... ids) {
    Response response = new Response();

    JpaSecurity sec = security.get();
    JpaSecurity.AccessType type = JpaSecurity.CAN_READ;
    try {
      type = JpaSecurity.AccessType.valueOf(perm.toUpperCase());
    } catch (Exception e) {
    }

    try {
      sec.check(type, model, ids);
      checkSpecialModel(model, ids, AccessType.READ);
      response.setStatus(Response.STATUS_SUCCESS);
    } catch (Exception e) {
      response.addError(perm, e.getMessage());
      response.setStatus(Response.STATUS_VALIDATION_ERROR);
    }
    return response;
  }

  private List<String> getSortBy(Request request) {

    final List<String> sortBy = new ArrayList<>();
    final List<String> sortOn = new ArrayList<>();
    final Mapper mapper = Mapper.of(model);

    boolean unique = false;
    boolean desc = true;

    if (request.getSortBy() != null) {
      sortOn.addAll(request.getSortBy());
    }
    if (sortOn.isEmpty()) {
      Property nameField = mapper.getNameField();
      if (nameField == null) {
        nameField = mapper.getProperty("name");
      }
      if (nameField == null) {
        nameField = mapper.getProperty("code");
      }
      if (nameField != null) {
        sortOn.add(nameField.getName());
      }
    }

    for (String spec : sortOn) {
      String name = spec;
      if (name.startsWith("-")) {
        name = name.substring(1);
      } else {
        desc = false;
      }
      Property property = mapper.getProperty(name);
      if (property == null || property.isPrimary()) {
        // dotted field or primary key
        sortBy.add(spec);
        continue;
      }
      if (property.isReference()) {
        // use name field to sort many-to-one column
        Mapper m = Mapper.of(property.getTarget());
        Property p = m.getNameField();
        if (p != null) {
          spec = spec + "." + p.getName();
        }
      }
      if (property.isUnique() && property.isRequired()) {
        unique = true;
      }
      sortBy.add(spec);
    }

    if (!unique && !(sortBy.contains("id") || sortBy.contains("-id"))) {
      sortBy.add(desc ? "-id" : "id");
    }

    return sortBy;
  }

  private Criteria getCriteria(Request request) {
    if (request.getData() != null) {
      Object domain = request.getData().get("_domain");
      if (domain != null) {
        try {
          String qs = request.getCriteria().createQuery(model).toString();
          JPA.em().createQuery(qs);
        } catch (Exception e) {
          LOG.error("Error: " + e.getMessage(), e);
          throw new IllegalArgumentException("Invalid domain: " + domain, e);
        }
      }
    }
    return request.getCriteria();
  }

  private Query<?> getQuery(Request request) {
    return getQuery(request, security.get().getFilter(JpaSecurity.CAN_READ, model));
  }

  private Query<?> getQuery(Request request, Filter filter) {
    final Criteria criteria = getCriteria(request);
    final Query<?> query;

    if (criteria != null) {
      query = criteria.createQuery(model, filter);
    } else if (filter != null) {
      query = filter.build(model);
    } else {
      query = JPA.all(model);
    }

    query.translate(request.isTranslate());
    for (String spec : getSortBy(request)) {
      query.order(spec);
    }

    return query;
  }

  private Query<?> getSearchQuery(Request request, Filter filter) {
    if (filter == null) return getQuery(request);
    return getQuery(request, filter);
  }

  @Nullable
  private Filter getParentFilter(Request request) {
    final Context context = request.getContext();
    if (context == null) {
      return null;
    }

    final Context parentContext = context.getParent();
    if (parentContext == null) {
      return null;
    }

    @SuppressWarnings("unchecked")
    final Class<Model> parentModel =
        (Class<Model>) classForName((String) parentContext.get("_model"));
    final Long parentId = (Long) parentContext.get("id");

    if (!security.get().isPermitted(JpaSecurity.CAN_READ, parentModel, parentId)) {
      return null;
    }

    final Mapper mapper = Mapper.of(parentModel);
    final String fieldName = (String) context.get("_field");
    final Property property = mapper.getProperty(fieldName);

    if (property == null
        || !property.isCollection()
        || !property.getTarget().isAssignableFrom(model)) {
      return null;
    }

    return new JPQLFilter(
        "self.id IN (SELECT __item.id FROM %s __parent JOIN __parent.%s __item WHERE __parent.id = ?)"
            .formatted(parentModel.getSimpleName(), property.getName()),
        parentId);
  }

  private Class<?> classForName(String name) {
    try {
      return Class.forName(name);
    } catch (ClassNotFoundException e) {
      throw new RuntimeException(e);
    }
  }

  @SuppressWarnings("all")
  public Response search(Request request) {
    Filter filter = security.get().getFilter(JpaSecurity.CAN_READ, model);

    if (filter != null) {
      final Filter parentFilter = getParentFilter(request);
      if (parentFilter != null) {
        filter = Filter.or(filter, parentFilter);
      }
    } else {
      security.get().check(JpaSecurity.CAN_READ, model);
    }

    User currentUser = AuthUtils.getUser();
    if ((MFA.class.isAssignableFrom(model) || UserToken.class.isAssignableFrom(model))
        && currentUser != null
        && !AuthUtils.isAdmin(currentUser)) {
      Filter specialModelFilters = new JPQLFilter("self.owner.id = ?", currentUser.getId());
      filter = filter == null ? specialModelFilters : Filter.and(filter, specialModelFilters);
    }

    if (LOG.isTraceEnabled()) {
      LOG.trace("Searching '{}' with {}", model.getCanonicalName(), request.getData());
    } else {
      LOG.debug("Searching '{}'", model.getCanonicalName());
    }

    firePreRequestEvent(RequestEvent.SEARCH, request);

    Response response = new Response();

    int offset = request.getOffset();
    int limit = request.getLimit();

    Query<?> query = getSearchQuery(request, filter).readOnly();
    List<?> data = null;
    String[] dottedFields = null;
    try {
      if (limit > 0) {
        response.setTotal(query.count());
      }
      if (request.getFields() != null) {
        Query<?>.Selector selector = query.select(request.getFields().toArray(new String[] {}));
        LOG.debug("JPQL: {}", selector);
        data = selector.fetch(limit, offset);
        dottedFields =
            request.getFields().stream()
                .filter(field -> field.contains("."))
                .toArray(String[]::new);
      } else {
        LOG.debug("JPQL: {}", query);
        data = query.fetch(limit, offset);
      }
      if (limit <= 0) {
        response.setTotal(data.size());
      }
    } catch (Exception e) {
      EntityTransaction txn = JPA.em().getTransaction();
      if (txn.isActive()) {
        txn.rollback();
      }
      data = new ArrayList<>();
      LOG.error("Error: {}", e, e);
    }

    LOG.debug("Records found: {}", data.size());

    final Repository repo = JpaRepository.of(model);
    final List<Object> jsonData = new ArrayList<>();

    final JpaSecurity jpaSecurity = security.get();
    for (Object item : data) {
      if (item instanceof Model) {
        item = toMap(item);
      }
      if (item instanceof Map) {
        Map<String, Object> map = (Map) item;
        removeNotPermitted(map, dottedFields);
        item = repo.populate(map, request.getContext());
        Translator.applyTranslatables(map, model);
        item = removePasswordFields((Map<String, Object>) item, model);
      }
      jsonData.add(item);
    }

    try {
      // check for children (used by tree view)
      doChildCount(request, jsonData);
    } catch (NullPointerException | ClassCastException e) {
    }

    response.setData(jsonData);
    response.setOffset(offset);
    response.setStatus(Response.STATUS_SUCCESS);

    firePostRequestEvent(RequestEvent.SEARCH, request, response);

    return response;
  }

  @SuppressWarnings("all")
  private void doChildCount(Request request, List<?> result)
      throws NullPointerException, ClassCastException {

    if (result == null || result.isEmpty()) {
      return;
    }

    final Map context = (Map) request.getData().get("_domainContext");
    final Map childOn = (Map) context.get("_childOn");
    final String countOn = (String) context.get("_countOn");

    if (countOn == null && childOn == null) {
      return;
    }

    final StringBuilder builder = new StringBuilder();
    final List ids = new ArrayList<>();

    for (Object item : result) {
      ids.add(((Map) item).get("id"));
    }

    String modelName = model.getName();
    String parentName = countOn;
    if (childOn != null) {
      modelName = (String) childOn.get("model");
      parentName = (String) childOn.get("parent");
    }

    List.of(modelName, parentName).stream()
        .filter(name -> !NAME_PATTERN.matcher(name).matches())
        .findAny()
        .ifPresent(
            name -> {
              throw new IllegalArgumentException("Invalid name: %s".formatted(name));
            });

    // Check if parent field is a JSON custom field (e.g., attrs.parent)
    var isJsonParent = false;
    var dotIndex = parentName.indexOf('.');
    if (dotIndex > 0) {
      try {
        var modelClass = Class.forName(modelName);
        var mapper = Mapper.of(modelClass);
        var baseProp = mapper.getProperty(parentName.substring(0, dotIndex));
        isJsonParent = baseProp != null && baseProp.isJson();
      } catch (ClassNotFoundException e) {
        throw new RuntimeException("Invalid model: " + modelName, e);
      }
    }

    if (isJsonParent) {
      var jsonField = parentName.substring(0, dotIndex);
      var jsonPath = parentName.substring(dotIndex + 1);
      // JSON many-to-one references store values as {"id": N, ...},
      // so extract the nested "id" to match against parent IDs
      var jsonExtract = "json_extract_text(self." + jsonField + ", '" + jsonPath + "', 'id')";
      builder
          .append("SELECT new map(")
          .append(jsonExtract)
          .append(" as id, count(self.id) as count) FROM ")
          .append(modelName)
          .append(" self ")
          .append("WHERE ")
          .append(jsonExtract)
          .append(" IN (:ids) GROUP BY ")
          .append(jsonExtract);
    } else {
      builder
          .append("SELECT new map(_parent.id as id, count(self.id) as count) FROM ")
          .append(modelName)
          .append(" self ")
          .append("LEFT JOIN self.")
          .append(parentName)
          .append(" AS _parent ")
          .append("WHERE _parent.id IN (:ids) GROUP BY _parent");
    }

    var q = JPA.em().createQuery(builder.toString());
    var paramIds =
        isJsonParent ? ids.stream().map(id -> id == null ? null : id.toString()).toList() : ids;

    q.setParameter("ids", paramIds);

    QueryBinder.of(q).setReadOnly();

    Map counts = new HashMap<>();
    for (Object item : q.getResultList()) {
      Object id = ((Map) item).get("id");
      if (isJsonParent && id instanceof String sid) {
        try {
          id = Long.valueOf(sid);
        } catch (NumberFormatException e) {
          // keep as string
        }
      }
      counts.put(id, ((Map) item).get("count"));
    }

    for (Object item : result) {
      ((Map) item).put("_children", counts.get(((Map) item).get("id")));
    }
  }

  private static final int DEFAULT_EXPORT_MAX_SIZE = -1;
  private static final int DEFAULT_EXPORT_FETCH_SIZE = 500;
  private static final boolean DEFAULT_EXPORT_COLLECTIONS_ENABLED = false;
  private static final String DEFAULT_EXPORT_COLLECTIONS_SEPARATOR = " | ";

  private static final int EXPORT_MAX_SIZE =
      AppSettings.get().getInt(AvailableAppSettings.DATA_EXPORT_MAX_SIZE, DEFAULT_EXPORT_MAX_SIZE);
  private static final int EXPORT_FETCH_SIZE =
      AppSettings.get()
          .getInt(AvailableAppSettings.DATA_EXPORT_FETCH_SIZE, DEFAULT_EXPORT_FETCH_SIZE);
  private static final boolean EXPORT_COLLECTION_ENABLED =
      AppSettings.get()
          .getBoolean(
              AvailableAppSettings.DATA_EXPORT_COLLECTIONS_ENABLED,
              DEFAULT_EXPORT_COLLECTIONS_ENABLED);
  private static final String EXPORT_COLLECTION_SEPARATOR =
      AppSettings.get()
          .get(
              AvailableAppSettings.DATA_EXPORT_COLLECTIONS_SEPARATOR,
              DEFAULT_EXPORT_COLLECTIONS_SEPARATOR);

  public Response export(Request request, Charset charset) {
    return export(request, charset, AppFilter.getLocale(), ';');
  }

  public Response export(Request request, Charset charset, Locale locale, char separator) {
    security.get().check(JpaSecurity.CAN_READ, model);
    security.get().check(JpaSecurity.CAN_EXPORT, model);

    if (MFA.class.isAssignableFrom(model) || UserToken.class.isAssignableFrom(model)) {
      final AuthSecurityException cause = new AuthSecurityException(AccessType.EXPORT, model);
      throw new UnauthorizedException(cause.getMessage(), cause);
    }

    if (LOG.isTraceEnabled()) {
      LOG.trace("Exporting '{}' with {}", model.getName(), request.getData());
    } else {
      LOG.debug("Exporting '{}'", model.getName());
    }

    firePreRequestEvent(RequestEvent.EXPORT, request);

    final Response response = new Response();
    final Map<String, Object> data = new HashMap<>();

    try {
      final java.nio.file.Path tempFile = TempFiles.createTempFile(null, ".csv");
      try (final OutputStream os = new FileOutputStream(tempFile.toFile())) {
        try (final Writer writer = new OutputStreamWriter(os, charset)) {
          if (StandardCharsets.UTF_8.equals(charset)) {
            writer.write('\ufeff');
          }
          data.put("exportSize", export(request, writer, locale, separator));
        }
      }
      data.put("fileName", tempFile.toFile().getName());
      response.setData(data);
    } catch (IOException e) {
      response.setException(e);
    }

    firePostRequestEvent(RequestEvent.EXPORT, request, response);

    return response;
  }

  private static final Set<String> EXCLUDED_EXPORT_TYPES =
      Set.of("panel", "button", "label", "spacer", "separator");

  @SuppressWarnings("all")
  private int export(Request request, Writer writer, Locale locale, char separator)
      throws IOException {

    List<String> fields = request.getFields();
    List<String> header = new ArrayList<>();
    List<String> names = new ArrayList<>();
    Set<String> translatableNames = new HashSet<>();
    Map<Integer, Map<String, String>> selection = new HashMap<>();
    Map<String, Map<String, Object>> jsonFieldsMap = new HashMap<>();

    Mapper mapper = Mapper.of(model);
    MetaPermissions perms = Beans.get(MetaPermissions.class);

    final Function<String, Map<String, Object>> findJsonFields =
        name ->
            jsonFieldsMap.computeIfAbsent(
                name,
                (n) ->
                    MetaJsonRecord.class.isAssignableFrom(model)
                        ? MetaStore.findJsonFields((String) request.getContext().get("jsonModel"))
                        : MetaStore.findJsonFields(model.getName(), n));

    final Function<String, List<String>> findJsonPaths =
        name -> {
          final Map<String, Object> map = findJsonFields.apply(name);
          return map == null
              ? Collections.EMPTY_LIST
              : map.entrySet().stream()
                  .filter(
                      entry -> {
                        final Object value = entry.getValue();
                        if (value instanceof Map<?, ?> mapInstance) {
                          return !EXCLUDED_EXPORT_TYPES.contains(mapInstance.get("type"));
                        }
                        return true;
                      })
                  .map(Entry::getKey)
                  .map(n -> name + "." + n)
                  .collect(Collectors.toList());
        };

    if (fields == null) {
      fields = new ArrayList<>();
    }

    if (fields.isEmpty() && MetaJsonRecord.class.isAssignableFrom(model)) {
      fields.add("id");
      fields.addAll(findJsonPaths.apply("attrs"));
    }

    if (fields.isEmpty()) {
      fields.add("id");
      try {
        fields.add(mapper.getNameField().getName());
      } catch (Exception e) {
      }

      for (Property property : mapper.getProperties()) {
        if (property.isPrimary()
            || property.isTransient()
            || property.isVersion()
            || property.isPassword()
            || property.getType() == PropertyType.BINARY) {
          continue;
        }
        String name = property.getName();
        if (fields.contains(name) || name.matches("^(created|updated)(On|By)$")) {
          continue;
        }
        if (property.isJson()) {
          fields.addAll(findJsonPaths.apply(property.getName()));
        } else {
          fields.add(name);
        }
      }
    }

    final ResourceBundle bundle = I18n.getBundle(locale);

    fieldsLoop:
    for (String field : fields) {
      Iterator<String> iter = Splitter.on(".").split(field).iterator();
      Property prop = mapper.getProperty(iter.next());

      if (prop == null) {
        continue;
      }

      if (!perms.canExport(AuthUtils.getUser(), getModel().getName(), prop.getName())) {
        continue;
      }

      while (iter.hasNext() && prop != null && !prop.isJson()) {
        prop = Mapper.of(prop.getTarget()).getProperty(iter.next());
        if (prop == null
            || !perms.canExport(AuthUtils.getUser(), prop.getEntity().getName(), prop.getName())) {
          continue fieldsLoop;
        }
      }
      if (prop.isTransient()
          || prop.isPassword()
          || (prop.isCollection() && !EXPORT_COLLECTION_ENABLED)
          || prop.getType() == PropertyType.BINARY) {
        continue;
      }
      if (prop.isJson() && !iter.hasNext()) {
        continue;
      }

      String name = prop.getName();
      String title = prop.getTitle();
      if (iter != null) {
        name = field;
      }

      List<Selection.Option> options = MetaStore.getSelectionList(prop.getSelection());

      if (prop.isJson()) {
        Map<String, Object> jsonFields = findJsonFields.apply(prop.getName());
        Map<String, Object> jsonField = (Map) jsonFields.get(iter.next());
        name = field;
        if (jsonField != null) {
          title = (String) jsonField.get("title");
          if (title == null) {
            title = (String) jsonField.get("autoTitle");
          }
          options = (List) jsonField.get("selectionList");
          if ("many-to-one".equals(jsonField.get("type"))) {
            try {
              String targetName = jsonField.get("targetName").toString();
              targetName = targetName.substring(targetName.indexOf(".") + 1);
              name = name + "." + targetName;
            } catch (Exception e) {
            }
          }
        }
      }
      if (isBlank(title)) {
        title = Inflector.getInstance().humanize(prop.getName());
      }

      if (prop.isReference()) {
        prop = Mapper.of(prop.getTarget()).getNameField();
        if (prop == null || prop.isPassword()) {
          continue;
        }
        name = name + '.' + prop.getName();
      } else if (prop.isCollection()) {
        prop = Mapper.of(prop.getTarget()).getNameField();
        if (prop == null || prop.isPassword()) {
          continue;
        }
      } else if (options != null && !options.isEmpty()) {
        Map<String, String> map = new HashMap<>();
        for (Selection.Option option : options) {
          final String localizedTitle = getTranslation(bundle, option.getTitle());
          map.put(option.getValue(), localizedTitle);
        }
        selection.put(header.size(), map);
      }

      title = getTranslation(bundle, title);

      names.add(name);
      header.add(escapeCsv(title));

      if (prop.isTranslatable()
          || (prop.isCollection() && Mapper.of(prop.getTarget()).getNameField().isTranslatable())) {
        translatableNames.add(name);
      }
    }

    writer.write(Joiner.on(separator).join(header));

    int limit =
        EXPORT_MAX_SIZE > 0 ? Math.min(EXPORT_FETCH_SIZE, EXPORT_MAX_SIZE) : EXPORT_FETCH_SIZE;
    int offset = 0;
    int count = 0;

    request.setTranslate(false);
    Query<?> query = getQuery(request);
    Query<?>.Selector selector = query.select(names.toArray(new String[0]));

    List<Map> data = selector.fetch(limit, offset);

    final L10n formatter = L10n.getInstance(locale);

    while (!data.isEmpty()) {
      for (Map item : data) {
        Map<String, Object> row = (Map<String, Object>) item;
        List<String> line = new ArrayList<>();
        int index = 0;
        for (String field : names) {
          Object rowValue = row.get(field);
          Object objValue = rowValue == null ? "" : rowValue;

          String strValue = null;
          if (objValue instanceof List) {
            List<String> parts = new ArrayList<>();
            String nameField = getMapper(mapper, field).getNameField().getName();
            for (Map<String, Object> itemVal : (List<Map<String, Object>>) objValue) {
              parts.add(
                  format(
                      itemVal.get(nameField),
                      translatableNames,
                      formatter,
                      names,
                      index,
                      bundle,
                      selection));
            }
            strValue = Joiner.on(EXPORT_COLLECTION_SEPARATOR).join(parts);
          } else {
            if (objValue instanceof Map) {
              objValue =
                  ((Map<String, Object>) objValue)
                      .get(getMapper(mapper, field).getNameField().getName());
            }
            strValue =
                format(objValue, translatableNames, formatter, names, index, bundle, selection);
          }

          line.add(escapeCsv(strValue.toString()));
          ++index;
        }
        writer.write("\n");
        writer.write(Joiner.on(separator).join(line));
      }

      count += data.size();

      int nextLimit = limit;
      if (EXPORT_MAX_SIZE > -1) {
        if (count >= EXPORT_MAX_SIZE) {
          break;
        }
        nextLimit = Math.min(limit, EXPORT_MAX_SIZE - count);
      }

      offset += limit;
      data = selector.fetch(nextLimit, offset);
    }

    Response response = new Response();
    response.setTotal(count);

    return count;
  }

  private String format(
      Object objValue,
      Set<String> translatableNames,
      L10n formatter,
      List<String> names,
      int index,
      ResourceBundle bundle,
      Map<Integer, Map<String, String>> selection) {
    if (selection.containsKey(index)) {
      final Map sel = selection.get(index);
      objValue =
          Arrays.stream(objValue.toString().split("\\s*,\\s*"))
              .map(
                  part -> {
                    Object val = sel.get(part);
                    return ObjectUtils.isEmpty(val) ? part : val;
                  })
              .filter(java.util.Objects::nonNull)
              .map(String::valueOf)
              .collect(Collectors.joining(", "));
    }

    if (objValue instanceof String string) {
      if (translatableNames.contains(names.get(index))) {
        objValue = getValueTranslation(bundle, string);
      }
    } else if (objValue instanceof Number number) {
      objValue = formatter.format(number, false);
    } else if (objValue instanceof LocalDate localDate) {
      objValue = formatter.format(localDate);
    } else if (objValue instanceof LocalTime localTime) {
      objValue = formatter.format(localTime);
    } else if (objValue instanceof LocalDateTime localDateTime) {
      objValue = formatter.format(localDateTime);
    } else if (objValue instanceof ZonedDateTime zonedDateTime) {
      objValue = formatter.format(zonedDateTime);
    } else if (objValue instanceof Enum<?> enumVal) {
      objValue = getTranslation(bundle, getTitle(enumVal));
    }
    return objValue == null ? "" : objValue.toString();
  }

  private Mapper getMapper(Mapper mapper, String field) {
    if (field == null || "".equals(field.trim())) return null;
    Iterator<String> names = Splitter.on(".").split(field).iterator();
    while (names.hasNext()) {
      Property property = mapper.getProperty(names.next());
      if (property == null) return null;
      if (property.getTarget() == null) return null;
      mapper = Mapper.of(property.getTarget());
    }
    return mapper;
  }

  private String getTranslation(ResourceBundle bundle, String text) {
    return Optional.ofNullable(bundle.getString(text)).filter(StringUtils::notBlank).orElse(text);
  }

  private String getValueTranslation(ResourceBundle bundle, String text) {
    final String key = "value:" + text;
    return Optional.ofNullable(bundle.getString(key))
        .filter(StringUtils::notBlank)
        .filter(translation -> !Objects.equals(key, translation))
        .orElse(text);
  }

  private String getTitle(Enum<?> value) {
    final Field field;
    try {
      field = value.getClass().getField(value.name());
    } catch (NoSuchFieldException | SecurityException e) {
      throw new RuntimeException(e);
    }
    return Optional.ofNullable(field.getAnnotation(Widget.class))
        .map(Widget::title)
        .orElseGet(() -> Inflector.getInstance().titleize(value.toString()));
  }

  private String escapeCsv(String value) {
    if (value == null) return "";
    if (value.indexOf('"') > -1) value = value.replaceAll("\"", "\"\"");
    return '"' + value + '"';
  }

  public Response read(long id) {
    security.get().check(JpaSecurity.CAN_READ, model, id);

    Request request = newRequest(null, id);
    final Response response = new Response();
    final List<Object> data = new ArrayList<>();

    firePreRequestEvent(RequestEvent.READ, request);

    final Repository<?> repository = JpaRepository.of(model);
    final Model entity = repository.find(id);

    checkSpecialAllow(entity, AccessType.READ);

    if (entity != null) {
      data.add(
          removePasswordFields(
              repository.populate(toMap(entity, request), request.getContext()), model));
    }
    response.setData(data);
    response.setStatus(Response.STATUS_SUCCESS);

    firePostRequestEvent(RequestEvent.READ, request, response);

    return response;
  }

  public Response fetch(long id, Request request) {
    security.get().check(JpaSecurity.CAN_READ, model, id);

    Request req = newRequest(request, id);

    firePreRequestEvent(RequestEvent.FETCH, req);

    final Response response = new Response();
    final Repository<?> repository = JpaRepository.of(model);
    final Model entity = repository.find(id);

    if (entity == null) {
      throw new OptimisticLockException(new StaleObjectStateException(model.getName(), id));
    }

    checkSpecialAllow(entity, AccessType.READ);

    final List<Object> data = new ArrayList<>();

    data.add(
        removePasswordFields(
            repository.populate(toMap(entity, request), request.getContext()), model));

    response.setStatus(Response.STATUS_SUCCESS);
    response.setData(data);

    firePostRequestEvent(RequestEvent.FETCH, req, response);

    return response;
  }

  private Map<String, Object> toMap(Model entity, Request request) {
    final String[] fields =
        request.getFields() == null ? null : request.getFields().toArray(new String[] {});
    final Map<String, Object> map = toMap(entity, filterPermitted(entity, fields));
    final Map<String, Object> values = mergeRelated(request, entity, map);
    final Map<String, Object> select = request.getSelect();

    if (ObjectUtils.notEmpty(select)) {
      return mergeGraph(values, toGraph(entity, select));
    }

    return values;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> toGraph(Model entity, Map<String, Object> select) {
    final Map<String, Object> result = new HashMap<>();
    final Mapper mapper = Mapper.of(EntityHelper.getEntityClass(entity));
    final Property nameProperty =
        mapper.getNameField() == null ? mapper.getProperty("code") : mapper.getNameField();

    result.put("id", entity.getId());
    result.put("$version", entity.getVersion());

    if (entity.getCid() != null) result.put("cid", entity.getCid());
    if (Boolean.TRUE.equals(entity.isSelected())) result.put("selected", entity.isSelected());

    if (nameProperty != null && !nameProperty.isPassword()) {
      result.put(nameProperty.getName(), nameProperty.get(entity));
    }

    String[] names = filterPermitted(entity, select.keySet().toArray(new String[] {}));

    for (String name : names) {
      Object selector = select.get(name);
      Property property = mapper.getProperty(name);

      if (Boolean.FALSE.equals((selector)) || property == null) {
        continue;
      }

      if (property.isPassword()) {
        continue;
      }

      Object value = property.get(entity);
      if (value == null) {
        result.put(name, value);
        continue;
      }

      Map<String, Object> selectorMap =
          selector instanceof Map ? (Map<String, Object>) selector : Collections.emptyMap();

      if (property.isReference()) {
        value = toGraph((Model) value, selectorMap);
      }

      if (property.isCollection()) {
        value =
            ((Collection<?>) value)
                .stream()
                    .map(item -> toGraph((Model) item, selectorMap))
                    .collect(Collectors.toList());
      }

      result.put(name, value);

      if (property.isTranslatable() && value instanceof String) {
        Translator.translate(result, property);
      }
    }

    return result;
  }

  @SuppressWarnings("all")
  private Map<String, Object> mergeRelated(
      Request request, Model entity, Map<String, Object> values) {
    final JpaSecurity jpaSecurity = security.get();
    final Map<String, List<String>> related = request.getRelated();
    if (related == null) {
      return values;
    }
    final Mapper mapper = Mapper.of(model);
    related.entrySet().stream()
        .filter(e -> e.getValue() != null)
        .filter(e -> e.getValue().size() > 0)
        .forEach(
            e -> {
              final String name = e.getKey();
              final String[] names = e.getValue().toArray(new String[] {});
              Object old = values.get(name);
              Object value = mapper.get(entity, name);
              if (value instanceof Collection<?> collection) {
                value =
                    collection.stream()
                        .map(input -> toMap(input, names))
                        .collect(Collectors.toList());
              } else if (value instanceof Model modelValue) {
                final Class<? extends Model> modelClass = EntityHelper.getEntityClass(modelValue);
                if (jpaSecurity.isPermitted(JpaSecurity.CAN_READ, modelClass, modelValue.getId())) {
                  value = toMap(value, filterPermitted(value, names));
                } else {
                  value = toMap(value, "id");
                }
                if (old instanceof Map map) {
                  value = mergeMaps((Map) value, map);
                }
              }
              values.put(name, value);
            });
    return values;
  }

  @SuppressWarnings("all")
  private Map<String, Object> mergeMaps(Map<String, Object> target, Map<String, Object> source) {
    if (target == null || source == null || source.isEmpty()) {
      return target;
    }
    for (String key : source.keySet()) {
      Object old = source.get(key);
      Object val = target.get(key);
      if (val instanceof Map map && old instanceof Map oldMap) {
        mergeMaps(map, oldMap);
      } else if (val == null) {
        target.put(key, old);
      }
    }
    return target;
  }

  @SuppressWarnings("all")
  private Map<String, Object> mergeGraph(Map<String, Object> target, Map<String, Object> graph) {
    if (target == null || graph == null || graph.isEmpty()) {
      return target;
    }
    for (Map.Entry<String, Object> entry : graph.entrySet()) {
      String name = entry.getKey();
      Object value = entry.getValue();
      Object old = target.get(name);

      if (value instanceof Map map && old instanceof Map oldMap) {
        value = mergeGraph(oldMap, map);
      }

      if (value instanceof Collection && old instanceof Collection) {
        Collection<Map> newItems = (Collection<Map>) value;
        Collection<Map> oldItems = (Collection<Map>) old;
        value =
            oldItems.stream()
                .map(
                    item ->
                        newItems.stream()
                            .filter(x -> Objects.equals(x.get("id"), item.get("id")))
                            .findFirst()
                            .map(found -> mergeGraph(item, found))
                            .orElse(item))
                .collect(Collectors.toList());
      }

      target.put(name, value);
    }

    return target;
  }

  public Response verify(Request request) {
    Response response = new Response();
    try {
      JPA.verify(model, request.getData());
      response.setStatus(Response.STATUS_SUCCESS);
    } catch (OptimisticLockException e) {
      response.setStatus(Response.STATUS_VALIDATION_ERROR);
    }
    return response;
  }

  /**
   * Handles User-specific save logic with restricted field enforcement for non-admins.
   *
   * <p>Non-admin users are rejected if they attempt to modify restricted fields on any user record.
   */
  private void handleUserSave(Map<String, Object> values) {
    final User currentUser = AuthUtils.getUser();

    if (currentUser != null && !AuthUtils.isAdmin(currentUser)) {
      enforceRestrictedFields(values);
    }
  }

  /** Handles change password logic for User. */
  private void handleUserChangePassword(User user, Map<String, Object> values) {
    final String password = (String) values.get("password");
    if (StringUtils.notBlank(password)) {
      AuthService.getInstance().changePassword(user, password);
    }
  }

  /**
   * Handles User-specific mass update logic.
   *
   * <p>Non-admin users are rejected if they attempt to modify restricted fields on any user record.
   */
  private void handleUserMassUpdate(Map<String, Object> values) {
    final User currentUser = AuthUtils.getUser();

    if (currentUser != null && !AuthUtils.isAdmin(currentUser)) {
      enforceRestrictedFields(values);
    }

    // Never allow mass update password
    if (values.containsKey("password")) {
      final AuthSecurityException cause = new AuthSecurityException(AccessType.WRITE, model);
      throw new UnauthorizedException(cause.getMessage(), cause);
    }
  }

  /** Throws an error if a non-admin user attempts to modify restricted fields on a user record. */
  private void enforceRestrictedFields(Map<String, Object> values) {
    for (String field : USER_RESTRICTED_FIELDS) {
      if (values.containsKey(field)) {
        final AuthSecurityException cause = new AuthSecurityException(AccessType.WRITE, model);
        throw new UnauthorizedException(cause.getMessage(), cause);
      }
    }
  }

  @SuppressWarnings("all")
  public Response save(final Request request) {

    final Response response = new Response();
    final Repository repository = JpaRepository.of(model);

    if (MFA.class.isAssignableFrom(model) || UserToken.class.isAssignableFrom(model)) {
      final AuthSecurityException cause = new AuthSecurityException(AccessType.WRITE, model);
      throw new UnauthorizedException(cause.getMessage(), cause);
    }

    final List<Object> records;

    if (ObjectUtils.isEmpty(request.getRecords())) {
      if (ObjectUtils.isEmpty(request.getData())) {
        response.setStatus(Response.STATUS_FAILURE);
        firePostRequestEvent(RequestEvent.SAVE, request, response);
        return response;
      }
      records = Collections.singletonList(request.getData());
    } else {
      records = request.getRecords();
    }

    firePreRequestEvent(RequestEvent.SAVE, request);

    final List<Object> data = new ArrayList<>();
    final String[] names;
    if (request.getFields() != null) {
      names = request.getFields().toArray(new String[0]);
    } else {
      names = new String[0];
    }

    final Mapper mapper = Mapper.of(model);

    JPA.runInTransaction(
        () -> {
          for (Object record : records) {

            if (record == null) {
              continue;
            }

            record = repository.validate((Map) record, request.getContext());

            final Long id = findId((Map) record);
            final JpaSecurity.AccessType accessType;

            // Check for permissions on main object
            if (id == null || id <= 0L) {
              accessType = JpaSecurity.CAN_CREATE;
              security.get().check(accessType, model);
            } else {
              accessType = JpaSecurity.CAN_WRITE;
              security.get().check(accessType, model, id);
            }

            // Handle restricted field enforcement for non-admins on User
            if (User.class.isAssignableFrom(model)) {
              handleUserSave((Map) record);
            }

            // Check for permissions on relational fields
            checkRelationalPermissions((Map<String, Object>) record, mapper);

            Map<String, Object> orig = (Map) ((Map) record).get("_original");
            JPA.verify(model, orig);

            Model bean = JPA.edit(model, (Map) record);

            // Handle user change password
            if (bean instanceof User user) {
              handleUserChangePassword(user, (Map) record);
            }

            bean = JPA.manage(bean);
            if (repository != null) {
              bean = repository.save(bean);
            }

            // check permission rules again
            security.get().check(accessType, model, bean.getId());

            // if it's a translation object, invalidate cache
            if (bean instanceof MetaTranslation) {
              I18nBundle.invalidate();
            }

            data.add(
                removePasswordFields(
                    repository.populate(toMap(bean, request), request.getContext()), model));
          }
        });

    response.setData(data);
    response.setStatus(Response.STATUS_SUCCESS);

    firePostRequestEvent(RequestEvent.SAVE, request, response);

    return response;
  }

  private void checkRelationalPermissions(Map<String, Object> recordMap, Mapper mapper) {
    // DMS permissions are saved with a dedicated endpoint: /ws/dms/{id}/permissions
    final boolean isDmsFile = DMSFile.class.isAssignableFrom(mapper.getBeanClass());

    for (final Iterator<Entry<String, Object>> it = recordMap.entrySet().iterator();
        it.hasNext(); ) {
      final Entry<String, Object> entry = it.next();
      final String name = entry.getKey();

      if (isDmsFile && "permissions".equals(name)) {
        it.remove();
        continue;
      }

      final Class<? extends Model> target =
          Optional.ofNullable(mapper.getProperty(name))
              .map(Property::getTarget)
              .map(targetClass -> (Class<? extends Model>) targetClass.asSubclass(Model.class))
              .orElse(null);

      if (target == null) {
        continue;
      }

      final Object value = entry.getValue();

      if (value instanceof Map) {
        @SuppressWarnings("unchecked")
        final Map<String, Object> valueMap = (Map<String, Object>) value;
        if (User.class.isAssignableFrom(target)) {
          if (!reduceToUserReference(valueMap)) {
            it.remove();
          }
          continue;
        }
        checkRelationalPermissions(valueMap, target);
      } else if (value instanceof Collection) {
        @SuppressWarnings("unchecked")
        final Collection<Map<String, Object>> values = ((Collection<Map<String, Object>>) value);
        if (User.class.isAssignableFrom(target)) {
          values.removeIf(valueMap -> !reduceToUserReference(valueMap));
          continue;
        }
        for (final Map<String, Object> valueMap : values) {
          checkRelationalPermissions(valueMap, target);
        }
      }
    }
  }

  /**
   * Reduces a nested User record to a bare {@code id} reference, in place.
   *
   * @return {@code true} if the record is a reference to an existing user and should be kept,
   *     {@code false} if it carries no usable id and should be dropped
   */
  private boolean reduceToUserReference(Map<String, Object> recordMap) {
    final Long id = findId(recordMap);
    recordMap.clear();
    if (id == null || id <= 0L) {
      return false;
    }
    recordMap.put("id", id);
    return true;
  }

  private void checkRelationalPermissions(
      Map<String, Object> recordMap, Class<? extends Model> target) {
    final Long valueId = findId(recordMap);
    AccessType accessType =
        valueId == null || valueId <= 0L ? JpaSecurity.CAN_READ : JpaSecurity.CAN_WRITE;

    if (MFA.class.isAssignableFrom(target) || UserToken.class.isAssignableFrom(target)) {
      final AuthSecurityException cause = new AuthSecurityException(accessType, target);
      throw new UnauthorizedException(cause.getMessage(), cause);
    }

    if (valueId == null || valueId <= 0L) {
      getSecurityWarner().check(JpaSecurity.CAN_CREATE, target);
    } else if (recordMap.containsKey("version")) {
      getSecurityWarner().check(JpaSecurity.CAN_WRITE, target, valueId);
    } else {
      recordMap.clear();
      recordMap.put("id", valueId);
      return;
    }
    checkRelationalPermissions(recordMap, Mapper.of(target));
  }

  @SuppressWarnings("unchecked")
  public Response updateMass(Request request) {

    security.get().check(JpaSecurity.CAN_WRITE, model);

    if (LOG.isTraceEnabled()) {
      LOG.trace("Mass update '{}' with", model.getCanonicalName(), request.getData());
    } else {
      LOG.debug("Mass update '{}'", model.getCanonicalName());
    }

    firePreRequestEvent(RequestEvent.MASS_UPDATE, request);

    Response response = new Response();
    MetaPermissions perms = Beans.get(MetaPermissions.class);

    Query<?> query = getQuery(request);
    List<?> data = request.getRecords();

    LOG.debug("JPQL: {}", query);

    @SuppressWarnings("all")
    Map<String, Object> values = (Map) data.getFirst();
    Mapper mapper = Mapper.of(model);

    for (Map.Entry<String, Object> entry : values.entrySet()) {
      String fieldName = entry.getKey();
      Property property = mapper.getProperty(fieldName);

      if (property == null) {
        throw new IllegalArgumentException("No such field: " + fieldName);
      }

      if (property.isPrimary()
          || property.isVersion()
          || property.isTransient()
          || property.isCollection()) {
        throw new IllegalArgumentException("Field cannot be mass updated: " + fieldName);
      }

      if (!perms.canWrite(AuthUtils.getUser(), model.getName(), fieldName)) {
        final AuthSecurityException cause = new AuthSecurityException(AccessType.WRITE, model);
        throw new UnauthorizedException(cause.getMessage(), cause);
      }
    }

    if (User.class.isAssignableFrom(model)) {
      handleUserMassUpdate(values);
    }

    if (MFA.class.isAssignableFrom(model) || UserToken.class.isAssignableFrom(model)) {
      final AuthSecurityException cause = new AuthSecurityException(AccessType.WRITE, model);
      throw new UnauthorizedException(cause.getMessage(), cause);
    }

    // like save, every updated record must be writable both before and after the update
    final boolean conditional = security.get().getFilter(JpaSecurity.CAN_WRITE, model) != null;

    final int total =
        JPA.callInTransaction(
            () -> {
              if (!conditional) {
                return query.update(values, AuthUtils.getUser());
              }
              final List<Long> ids = findIds(query);
              if (ids.isEmpty()) {
                return 0;
              }
              checkWritable(ids);
              int updated = 0;
              for (List<Long> chunk : Lists.partition(ids, MAX_IN_SIZE)) {
                updated += Filter.in("id", chunk).build(model).update(values, AuthUtils.getUser());
              }
              checkWritable(ids);
              return updated;
            });
    response.setTotal(total);

    LOG.debug("Records updated: {}", response.getTotal());

    response.setStatus(Response.STATUS_SUCCESS);

    firePostRequestEvent(RequestEvent.MASS_UPDATE, request, response);

    return response;
  }

  private static List<Long> findIds(Query<?> query) {
    return query.select("id").fetch(0, 0).stream()
        .map(row -> ((Number) row.get("id")).longValue())
        .distinct()
        .toList();
  }

  private void checkWritable(List<Long> ids) {
    for (List<Long> chunk : Lists.partition(ids, MAX_IN_SIZE)) {
      security.get().check(JpaSecurity.CAN_WRITE, model, chunk.toArray(Long[]::new));
    }
  }

  @SuppressWarnings("all")
  public Response remove(long id, Request request) {

    security.get().check(JpaSecurity.CAN_REMOVE, model, id);
    checkSpecialModel(model, new Long[] {id}, AccessType.REMOVE);
    final Response response = new Response();
    final Repository repository = JpaRepository.of(model);
    final Map<String, Object> data = new HashMap<>();

    data.put("id", id);
    data.put("version", request.getData().get("version"));

    Request req = newRequest(request, id);

    firePreRequestEvent(RequestEvent.REMOVE, req);

    final Model removedBean =
        JPA.callInTransaction(
            () -> {
              Model bean = JPA.edit(model, data);
              if (bean.getId() != null) {
                if (repository == null) {
                  JPA.remove(bean);
                } else {
                  repository.remove(bean);
                }
              }
              return bean;
            });

    response.setData(List.of(toMapCompact(removedBean)));
    response.setStatus(Response.STATUS_SUCCESS);

    firePostRequestEvent(RequestEvent.REMOVE, req, response);

    return response;
  }

  @SuppressWarnings("all")
  public Response remove(Request request) {

    final Response response = new Response();
    final Repository repository = JpaRepository.of(model);
    final List<Object> records = request.getRecords();

    if (records == null || records.isEmpty()) {
      return response.fail("No records provides.");
    }

    firePreRequestEvent(RequestEvent.REMOVE, request);

    JPA.runInTransaction(
        () -> {
          final List<Model> entities = new ArrayList<>();

          for (Object record : records) {
            Map map = (Map) record;
            Long id = Longs.tryParse(map.get("id").toString());
            Integer version = null;
            try {
              version = Ints.tryParse(map.get("version").toString());
            } catch (Exception e) {
            }

            security.get().check(JpaSecurity.CAN_REMOVE, model, id);
            Model bean = JPA.find(model, id);

            if (bean == null || (version != null && !Objects.equals(version, bean.getVersion()))) {
              throw new OptimisticLockException(new StaleObjectStateException(model.getName(), id));
            }

            checkSpecialAllow(bean, JpaSecurity.CAN_REMOVE);

            entities.add(bean);
          }

          for (Model entity : entities) {
            if (repository == null) {
              JPA.remove(entity);
            } else {
              repository.remove(entity);
            }
          }
        });

    response.setData(records);
    response.setStatus(Response.STATUS_SUCCESS);

    firePostRequestEvent(RequestEvent.REMOVE, request, response);

    return response;
  }

  private void fixLinks(Object bean) {
    if (bean == null) return;
    final Mapper mapper = Mapper.of(EntityHelper.getEntityClass(bean));
    for (Property prop : mapper.getProperties()) {
      if (prop.getType() == PropertyType.ONE_TO_MANY && prop.get(bean) != null) {
        for (Object item : (Collection<?>) prop.get(bean)) {
          prop.setAssociation(item, null);
          fixLinks(item);
        }
      }
    }
  }

  @SuppressWarnings("all")
  public Response copy(long id) {
    security.get().check(JpaSecurity.CAN_READ, model, id);
    security.get().check(JpaSecurity.CAN_CREATE, model, id);

    if (MFA.class.isAssignableFrom(model) || UserToken.class.isAssignableFrom(model)) {
      final AuthSecurityException cause = new AuthSecurityException(AccessType.WRITE, model);
      throw new UnauthorizedException(cause.getMessage(), cause);
    }

    final Request request = newRequest(null, id);
    final Response response = new Response();
    final Repository repository = JpaRepository.of(model);

    request.setRecords(Lists.newArrayList(id));

    firePreRequestEvent(RequestEvent.COPY, request);

    Model bean = JPA.find(model, id);
    if (repository == null) {
      bean = JPA.copy(bean, true);
    } else {
      bean = repository.copy(bean, true);
    }

    // break bi-directional links
    fixLinks(bean);

    response.setData(List.of(bean));
    response.setStatus(Response.STATUS_SUCCESS);

    firePostRequestEvent(RequestEvent.COPY, request, response);

    return response;
  }

  public ActionResponse action(ActionRequest request) {

    ActionResponse response = new ActionResponse();
    String[] parts = request.getAction().split("\\:");

    if (parts.length != 2) {
      response.setStatus(Response.STATUS_FAILURE);
      return response;
    }

    String controller = parts[0];
    String method = parts[1];

    try {
      Class<?> klass = Class.forName(controller);
      Method m = klass.getDeclaredMethod(method, ActionRequest.class, ActionResponse.class);
      Object obj = Beans.get(klass);

      m.setAccessible(true);
      m.invoke(obj, new Object[] {request, response});

      response.setStatus(Response.STATUS_SUCCESS);
    } catch (Exception e) {
      LOG.debug(e.toString(), e);
      response.setException(e);
    }
    return response;
  }

  /**
   * Get the name of the record. This method should be used to get the value of name field if it's a
   * function field.
   *
   * @param request the request containing the current values of the record
   * @return response with the updated values with record name
   */
  public Response getRecordName(Request request) {

    if (MFA.class.isAssignableFrom(model) || UserToken.class.isAssignableFrom(model)) {
      final AuthSecurityException cause = new AuthSecurityException(AccessType.READ, model);
      throw new UnauthorizedException(cause.getMessage(), cause);
    }

    Response response = new Response();

    Mapper mapper = Mapper.of(model);
    Map<String, Object> requestData = request.getData();

    final Long id = findId(requestData);
    if (id == null || id <= 0L) {
      response.setStatus(Response.STATUS_FAILURE);
      return response;
    }

    security.get().check(JpaSecurity.CAN_READ, model, id);

    final List<String> fields = request.getFields();
    String name = fields == null || fields.isEmpty() ? null : fields.getFirst();

    String selectName = null;

    // validate the requested name: it must resolve to a single field
    if (StringUtils.notBlank(name)) {
      Property prop =
          mapper.getProperty(name.indexOf('.') > 0 ? name.substring(0, name.indexOf('.')) : name);
      if (prop == null || prop.isPassword()) {
        response.setStatus(Response.STATUS_FAILURE);
        return response;
      }
      if (prop.isJson()) {
        // the attribute may carry a type cast (e.g. attrs.weight::decimal); strip it before lookup
        String attribute = name.substring(name.indexOf('.') + 1);
        final int cast = attribute.indexOf("::");
        if (cast > -1) {
          attribute = attribute.substring(0, cast);
        }
        Map<String, Object> jsonFields = MetaStore.findJsonFields(model.getName(), prop.getName());
        final Map<String, Object> jsonField = (Map<String, Object>) jsonFields.get(attribute);
        // reject unknown json fields as well as relational ones (reference or collection)
        if (jsonField == null || jsonField.containsKey("target")) {
          response.setStatus(Response.STATUS_FAILURE);
          return response;
        }
        try {
          selectName = JsonFunction.fromPath(name).toString();
        } catch (Exception e) {
          response.setStatus(Response.STATUS_FAILURE);
          return response;
        }
      } else if (!(prop.isTransient()
          || prop.isCollection()
          || prop.isReference()
          || prop.isImage()
          || prop.getType() == PropertyType.TEXT
          || prop.getType() == PropertyType.BINARY)) {
        selectName = "self." + prop.getName();
      } else {
        response.setStatus(Response.STATUS_FAILURE);
        return response;
      }
    }

    // fall back to the record's name field when no valid name is given
    if (selectName == null) {
      final Property nameField = mapper.getNameField();
      if (nameField != null && !nameField.isPassword()) {
        name = nameField.getName();
        selectName = "self." + name;
      } else {
        name = "id";
        selectName = "self.id";
      }
    }

    Request req = newRequest(null);
    req.setFields(Lists.newArrayList(selectName));
    req.setRecords(Lists.newArrayList(requestData));

    firePreRequestEvent(RequestEvent.FETCH_NAME, req);

    String qs =
        "SELECT %s FROM %s self WHERE self.id = :id".formatted(selectName, model.getSimpleName());

    jakarta.persistence.Query query = JPA.em().createQuery(qs);
    QueryBinder.of(query).setCacheable().setReadOnly().bind("id", id);

    final Map<String, Object> responseData = new HashMap<>();
    responseData.put("id", id);

    try {
      responseData.put(name, query.getSingleResult());
      response.setData(List.of(removePasswordFields(responseData, model)));
    } catch (NoResultException e) {
      response.setData(List.of());
    }

    response.setStatus(Response.STATUS_SUCCESS);

    firePostRequestEvent(RequestEvent.FETCH_NAME, req, response);

    return response;
  }

  public boolean isPermitted(AccessType accessType, Long id) {
    return security.get().isPermitted(accessType, model, id);
  }

  /**
   * Removes password field values from the given record map, including dotted field names and
   * nested record maps of relational fields.
   *
   * <p>The given map is not modified, a cleaned copy is returned.
   *
   * @param data the record map to clean up
   * @param modelClass the model class of the record
   * @return a copy of the given map with password fields removed
   */
  public static Map<String, Object> removePasswordFields(
      Map<String, Object> data, Class<?> modelClass) {
    if (data == null) {
      return data;
    }
    final Map<String, Object> result = new LinkedHashMap<>();
    data.forEach(
        (name, value) -> {
          final Property property = findProperty(modelClass, name);
          if (property != null && property.isPassword()) {
            return;
          }
          final Class<?> target = property == null ? null : property.getTarget();
          result.put(name, target == null ? value : removePasswordFields(value, target));
        });
    return result;
  }

  @SuppressWarnings("unchecked")
  private static Object removePasswordFields(Object value, Class<?> modelClass) {
    if (value instanceof Map) {
      return removePasswordFields((Map<String, Object>) value, modelClass);
    }
    if (value instanceof Collection) {
      return ((Collection<?>) value)
          .stream()
              .map(item -> removePasswordFields(item, modelClass))
              .collect(Collectors.toList());
    }
    return value;
  }

  /** Finds the property of the given simple or dotted field name, or null if it can't resolve. */
  private static Property findProperty(Class<?> modelClass, String name) {
    Class<?> target = modelClass;
    Property property = null;
    for (String part : name.split("\\.")) {
      property = target == null ? null : Mapper.of(target).getProperty(part);
      if (property == null) {
        return null;
      }
      target = property.getTarget();
    }
    return property;
  }

  /**
   * Removes not permitted fields in specified map.
   *
   * @param map data
   * @param names field names
   */
  protected void removeNotPermitted(Map<String, Object> map, String... names) {
    filterPermitted(name -> {}, map::remove, Mapper.toBean(model, map), names);
  }

  /**
   * Filters given field names so that only base fields and readable related fields remains.
   *
   * @param bean object
   * @param names field names
   * @return readable field names
   */
  protected String[] filterPermitted(Object bean, String... names) {
    final List<String> permittedNames = new ArrayList<>();
    filterPermitted(permittedNames::add, name -> {}, bean, names);

    if (permittedNames.isEmpty() && ObjectUtils.notEmpty(names)) {
      final Mapper mapper = Mapper.of(model);
      final String nameField =
          Optional.ofNullable(mapper.getNameField()).map(Property::getName).orElse("id");
      permittedNames.add(nameField);
    }

    return permittedNames.stream().toArray(String[]::new);
  }

  protected void filterPermitted(
      Consumer<String> permitted, Consumer<String> notPermitted, Object bean, String... names) {
    if (ObjectUtils.isEmpty(names)) {
      return;
    }

    final Mapper beanMapper = Mapper.of(EntityHelper.getEntityClass(bean));

    for (final String name : names) {
      final List<String> nameParts = Arrays.asList(name.split("\\."));
      if (nameParts.size() < 2) {
        permitted.accept(name);
        continue;
      }

      Object value = bean;
      Mapper mapper = beanMapper;
      String permittedName = name;
      for (int i = 0; i < nameParts.size(); ++i) {
        final String namePart = nameParts.get(i);
        value = mapper.get(value, namePart);
        if (!(value instanceof Model)) {
          break;
        }

        final Model modelValue = (Model) value;
        final Class<? extends Model> modelClass = EntityHelper.getEntityClass(modelValue);
        try {
          getSecurityWarner().check(JpaSecurity.CAN_READ, modelClass, modelValue.getId());

          if (MFA.class.isAssignableFrom(modelClass)
              || UserToken.class.isAssignableFrom(modelClass)) {
            final AuthSecurityException cause =
                new AuthSecurityException(AccessType.READ, modelClass);
            throw new UnauthorizedException(cause.getMessage(), cause);
          }
        } catch (UnauthorizedException e) {
          notPermitted.accept(name);
          permittedName = nameParts.subList(0, i + 1).stream().collect(Collectors.joining("."));
          break;
        }

        mapper = Mapper.of(modelClass);
      }
      if (StringUtils.notBlank(permittedName)) {
        permitted.accept(permittedName);
      }
    }
  }

  public static Map<String, Object> toMap(Object bean, String... names) {
    return _toMap(bean, unflatten(null, names), false, 0);
  }

  public static Map<String, Object> toMapCompact(Object bean) {
    return _toMap(bean, null, true, 1);
  }

  @SuppressWarnings("all")
  private static Map<String, Object> _toMap(
      Object bean, Map<String, Object> fields, boolean compact, int level) {

    if (bean == null) {
      return null;
    }

    bean = EntityHelper.getEntity(bean);

    if (fields == null) {
      fields = new HashMap<>();
    }

    Map<String, Object> result = new HashMap<>();
    Mapper mapper = Mapper.of(bean.getClass());

    boolean isSaved = ((Model) bean).getId() != null;
    boolean isCompact = compact || fields.containsKey("$version");

    final Set<Property> translatables = new HashSet<>();

    if ((isCompact && isSaved) || (isSaved && level >= 1) || (level > 1)) {

      Property pn = mapper.getNameField();
      Property pc = mapper.getProperty("code");

      if (pn != null && pn.isPassword()) {
        pn = null;
      }
      if (pc != null && pc.isPassword()) {
        pc = null;
      }

      result.put("id", mapper.get(bean, "id"));
      result.put("$version", mapper.get(bean, "version"));

      if (pn != null) {
        result.put(pn.getName(), mapper.get(bean, pn.getName()));
      }
      if (pc != null) {
        result.put(pc.getName(), mapper.get(bean, pc.getName()));
      }

      if (pn != null && pn.isTranslatable()) {
        Translator.translate(result, pn);
      }
      if (pc != null && pc.isTranslatable()) {
        Translator.translate(result, pc);
      }

      for (String name : fields.keySet()) {
        Property prop = mapper.getProperty(name);
        if (prop != null && prop.isPassword()) {
          continue;
        }
        Object child = mapper.get(bean, name);
        if (child instanceof Model) {
          child = _toMap(child, (Map) fields.get(name), true, level + 1);
        }
        result.put(name, child);
        Optional.ofNullable(mapper.getProperty(name))
            .filter(Property::isTranslatable)
            .ifPresent(property -> Translator.translate(result, property));
      }
      return result;
    }

    for (final Property prop : mapper.getProperties()) {

      String name = prop.getName();
      PropertyType type = prop.getType();

      if (type == PropertyType.BINARY || prop.isPassword()) {
        continue;
      }

      if (isSaved
          && !name.matches("id|version|archived")
          && !fields.isEmpty()
          && !fields.containsKey(name)) {
        continue;
      }

      Object value = mapper.get(bean, name);

      if (name.equals("archived") && value == null) {
        continue;
      }

      if (prop.isImage() && byte[].class.isInstance(value)) {
        value = new String((byte[]) value);
      }

      // decimal values should be rounded accordingly otherwise the
      // json mapper may use wrong scale.
      if (value instanceof BigDecimal decimal) {
        int scale = prop.getScale();
        if (decimal.scale() == 0 && scale > 0 && scale != decimal.scale()) {
          value = decimal.setScale(scale, RoundingMode.HALF_UP);
        }
      }

      if (value instanceof Model) { // m2o
        Map<String, Object> _fields = (Map) fields.get(prop.getName());
        value = _toMap(value, _fields, true, level + 1);
      }

      if (value instanceof Collection) { // o2m | m2m
        List<Object> items = new ArrayList<>();
        for (Model input : (Collection<Model>) value) {
          Map<String, Object> item;
          if (input.getId() != null) {
            item = _toMap(input, null, true, level + 1);
          } else {
            item = _toMap(input, null, false, 1);
          }
          if (item != null) {
            items.add(item);
          }
        }
        value = items;
      }

      result.put(name, value);

      if (prop.isTranslatable() && value instanceof String) {
        Translator.translate(result, prop);
      }

      // include custom enum value
      if (prop.isEnum() && value instanceof ValueEnum<?> valueEnum) {
        String enumName = ((Enum<?>) value).name();
        Object enumValue = valueEnum.getValue();
        if (!Objects.equals(enumName, enumValue)) {
          result.put(name + "$value", valueEnum.getValue());
        }
      }
    }

    return result;
  }

  @SuppressWarnings("all")
  private static Map<String, Object> unflatten(Map<String, Object> map, String... names) {
    if (map == null) map = new HashMap<>();
    if (names == null) return map;
    for (String name : names) {
      if (map.containsKey(name)) continue;
      if (name.contains(".")) {
        String[] parts = name.split("\\.", 2);
        Map<String, Object> child = (Map) map.get(parts[0]);
        if (child == null) {
          child = new HashMap<>();
        }
        map.put(parts[0], unflatten(child, parts[1]));
      } else {
        map.put(name, new HashMap<>());
      }
    }
    return map;
  }

  private void checkSpecialModel(Class<T> modelToCheck, Long[] ids, AccessType accessType) {
    if (!(MFA.class.isAssignableFrom(modelToCheck)
        || UserToken.class.isAssignableFrom(modelToCheck))) {
      return;
    }
    User currentUser = AuthUtils.getUser();
    if (currentUser == null || AuthUtils.isAdmin(currentUser)) {
      return;
    }
    if (ids == null || ids.length == 0) {
      return;
    }

    Set<Long> idSet = new HashSet<>(Arrays.asList(ids));
    Filter filter =
        new JPQLFilter("self.owner.id = ? AND self.id IN (?)", currentUser.getId(), idSet);
    if (filter.build(modelToCheck).count() == idSet.size()) {
      return;
    }

    final AuthSecurityException cause = new AuthSecurityException(accessType, model);
    throw new UnauthorizedException(cause.getMessage(), cause);
  }

  private void checkSpecialAllow(Model bean, AccessType accessType) {
    if (!(bean instanceof MFA || bean instanceof UserToken)) {
      return;
    }

    User currentUser = AuthUtils.getUser();
    if (currentUser == null || AuthUtils.isAdmin(currentUser)) {
      return;
    }

    User owner =
        bean instanceof MFA
            ? ((MFA) bean).getOwner()
            : bean instanceof UserToken ? ((UserToken) bean).getOwner() : null;

    if (owner == null || !currentUser.getId().equals(owner.getId())) {
      final AuthSecurityException cause = new AuthSecurityException(accessType, bean.getClass());
      throw new UnauthorizedException(cause.getMessage(), cause);
    }
  }
}
