/*
 * SPDX-FileCopyrightText: Axelor <https://axelor.com>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.axelor.db.encryption;

import static org.junit.jupiter.api.Assertions.*;

import com.axelor.common.crypto.BytesEncryptorPbkdf2Sha256;
import com.axelor.db.JPA;
import com.axelor.db.Query;
import com.axelor.file.temp.TempFiles;
import com.axelor.meta.db.MetaView;
import com.axelor.meta.service.MetaService;
import com.axelor.rpc.ActionResponse;
import com.axelor.rpc.Request;
import com.axelor.rpc.Resource;
import com.axelor.rpc.Response;
import com.axelor.test.db.SecureEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.inject.Inject;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;

/** Verifies that JPA field encryption works correctly for normal read/write operations: */
public class FieldsEncryptionTest extends BaseEncryptionTest {

  @Inject private Resource<SecureEntity> resource;

  @Inject private MetaService metaService;

  @Inject private ObjectMapper objectMapper;

  private static Long savedEntityId = 0L;

  @BeforeAll
  public static void beforeAll() {
    if (Query.of(SecureEntity.class).count() == 0) {
      JPA.runInTransaction(
          () -> {
            SecureEntity entity = new SecureEntity();
            entity.setMyString("PlainText");
            entity.setMySecureString("EncodedText");
            entity.setMyEncryptedString("EncodedOnlyText");
            entity.setMyBinary(("PlainByte").getBytes(StandardCharsets.UTF_8));
            entity.setMySecureBinary(("EncodedByte").getBytes(StandardCharsets.UTF_8));

            SecureEntity parent = new SecureEntity();
            parent.setCode("ParentSecretCode");
            parent.setMyString("ParentPlainText");
            parent.setMySecureString("ParentSecretString");
            parent.setMyEncryptedString("ParentEncryptedOnly");
            entity.setParent(parent);

            JPA.persist(entity);
            savedEntityId = entity.getId();
          });
    }
  }

  @SuppressWarnings("rawtypes")
  @Test
  @Order(1)
  public void dataInDatabaseShouldBeEncoded() {
    List result =
        JPA.em()
            .createNativeQuery(
                "SELECT my_string, my_secure_string, my_binary, my_secure_binary"
                    + " FROM secure_entity WHERE id = "
                    + savedEntityId)
            .getResultList();

    Object[] data = (Object[]) result.getFirst();

    assertEquals("PlainText", String.valueOf(data[0]));
    assertTrue(getStringEncryptor().isEncrypted(data[1].toString()));
    assertEquals("EncodedText", getStringEncryptor().decrypt(data[1].toString()));

    assertEquals("PlainByte", new String((byte[]) data[2], StandardCharsets.UTF_8));
    assertTrue(getBytesEncryptor().isEncrypted((byte[]) data[3]));
    assertArrayEquals(
        ("EncodedByte").getBytes(StandardCharsets.UTF_8),
        getBytesEncryptor().decrypt((byte[]) data[3]));
  }

  @Test
  @Order(2)
  public void nullEncryptedFieldsShouldStayNull() {
    final long[] savedId = {0L};

    inTransaction(
        () -> {
          SecureEntity entity = new SecureEntity();
          entity.setMySecureString(null);
          entity.setMySecureBinary(null);
          JPA.save(entity);
          savedId[0] = entity.getId();
        });

    inTransaction(
        () -> {
          SecureEntity entity = JPA.em().find(SecureEntity.class, savedId[0]);
          assertNotNull(entity);
          assertNull(entity.getMySecureString());
          assertNull(entity.getMySecureBinary());
        });
  }

  @Test
  @Order(3)
  public void reEncryptedFieldsShouldNotBeDoubleEncrypted() {
    final long[] savedId = {0L};
    final String plainText = "ToBeReEncrypted";
    final byte[] plainBytes = plainText.getBytes(StandardCharsets.UTF_8);

    inTransaction(
        () -> {
          SecureEntity entity = new SecureEntity();
          entity.setMySecureString(plainText);
          entity.setMySecureBinary(plainBytes);
          JPA.save(entity);
          savedId[0] = entity.getId();
        });

    // Read and re-save — simulates an update cycle
    inTransaction(
        () -> {
          SecureEntity entity = JPA.em().find(SecureEntity.class, savedId[0]);
          entity.setMyString("Hello");
          JPA.save(entity);
        });

    // Values should still be the original plain text, not double-encrypted
    inTransaction(
        () -> {
          SecureEntity entity = JPA.em().find(SecureEntity.class, savedId[0]);
          assertEquals(plainText, entity.getMySecureString());
          assertArrayEquals(plainBytes, entity.getMySecureBinary());
        });
  }

  @Test
  @Order(4)
  public void shouldDecodeEncodedData() {
    SecureEntity entity = JPA.em().find(SecureEntity.class, savedEntityId);

    assertEquals("PlainText", entity.getMyString());
    assertEquals("EncodedText", entity.getMySecureString());
    assertArrayEquals("PlainByte".getBytes(StandardCharsets.UTF_8), entity.getMyBinary());
    assertArrayEquals("EncodedByte".getBytes(StandardCharsets.UTF_8), entity.getMySecureBinary());
  }

  @Test
  @Order(5)
  @SuppressWarnings("unchecked")
  public void passwordFieldShouldNotBeExposedBySearchButEncryptedOnlyFieldShould() {
    Request request = new Request();
    request.setFields(List.of("id", "mySecureString", "myEncryptedString"));

    Response fetchResponse = resource.fetch(savedEntityId, request);
    Map<String, Object> fetched = (Map<String, Object>) fetchResponse.getItem(0);
    assertFalse(fetched.containsKey("mySecureString"));
    assertEquals("EncodedOnlyText", fetched.get("myEncryptedString"));

    Response response = resource.search(request);
    Map<String, Object> result =
        ((List<Map<String, Object>>) (List<?>) response.getData())
            .stream()
                .filter(item -> savedEntityId.equals(item.get("id")))
                .findFirst()
                .orElseThrow();

    assertFalse(result.containsKey("mySecureString"));
    assertEquals("EncodedOnlyText", result.get("myEncryptedString"));
  }

  @Test
  @Order(6)
  public void passwordFieldShouldNotBeExposedByActionResponseButEncryptedOnlyFieldShould()
      throws Exception {
    ActionResponse response = new ActionResponse();
    response.setValues(JPA.em().find(SecureEntity.class, savedEntityId));

    String modelResponse = objectMapper.writeValueAsString(response);
    assertFalse(modelResponse.contains("EncodedText"));
    assertTrue(modelResponse.contains("EncodedOnlyText"));
  }

  @Test
  @Order(7)
  @SuppressWarnings("unchecked")
  public void passwordFieldShouldNotBeExposedBySaveButEncryptedOnlyFieldShould() {
    Request request = new Request();
    request.setData(
        Map.of(
            "mySecureString",
            "SavePlaintext",
            "myEncryptedString",
            "SaveEncryptedOnlyPlaintext",
            "myString",
            "RegularValue"));

    Response response = resource.save(request);
    Map<String, Object> result = (Map<String, Object>) response.getItem(0);

    assertFalse(result.containsKey("mySecureString"));
    assertEquals("SaveEncryptedOnlyPlaintext", result.get("myEncryptedString"));
  }

  @Test
  @Order(8)
  @SuppressWarnings("unchecked")
  public void passwordFieldShouldNotBeExposedByExportButEncryptedOnlyFieldShould()
      throws Exception {
    Request request = new Request();
    request.setFields(List.of("myString", "mySecureString", "myEncryptedString"));

    Response response = resource.export(request, StandardCharsets.UTF_8);
    Map<String, Object> data = (Map<String, Object>) response.getData();
    String fileName = (String) data.get("fileName");
    String csv = Files.readString(TempFiles.findTempFile(fileName), StandardCharsets.UTF_8);

    assertFalse(csv.contains("EncodedText"));
    assertTrue(csv.contains("EncodedOnlyText"));
  }

  @Test
  @Order(9)
  public void passwordCodeFieldShouldNotBeExposedByCompactSerialization() {
    final long[] savedId = {0L};

    inTransaction(
        () -> {
          SecureEntity entity = new SecureEntity();
          entity.setCode("SecretCode");
          JPA.save(entity);
          savedId[0] = entity.getId();
        });

    Map<String, Object> map = Resource.toMapCompact(JPA.em().find(SecureEntity.class, savedId[0]));

    assertFalse(map.containsKey("code"));
  }

  @Test
  @Order(10)
  public void passwordFieldShouldNotBeExposedByRecordName() {
    // a password field or a relational path is not a valid name, so the request is
    // rejected and no password value can be exposed
    for (String name : List.of("mySecureString", "createdBy.password")) {
      Map<String, Object> data = new HashMap<>();
      data.put("id", savedEntityId);
      data.put("mySecureString", "RequestSecret");
      data.put("createdBy", Map.of("password", "RelatedRequestSecret"));

      Request request = new Request();
      request.setData(data);
      request.setFields(List.of(name));

      Response response = resource.getRecordName(request);

      assertEquals(Response.STATUS_FAILURE, response.getStatus());
      assertNull(response.getData());
    }
  }

  @Test
  @Order(11)
  @SuppressWarnings("unchecked")
  void passwordFieldShouldNotBeExposedByMetaServiceRunSearch() {
    inTransaction(
        () -> {
          MetaView view = new MetaView("secure-search");
          view.setTitle("Test");
          view.setType("search");
          view.setXml(
              """
              <search title="Test" name="secure-search" limit="10">
                <search-fields>
                  <field name="str" type="string"/>
                </search-fields>
                <result-fields>
                  <field name="secureString" type="string"/>
                  <field name="entityCode" type="string"/>
                  <field name="encryptedString" type="string"/>
                  <field name="parentEntity" type="reference"/>
                </result-fields>
                <select model="com.axelor.test.db.SecureEntity">
                  <field name="mySecureString" as="secureString"/>
                  <field name="code" as="entityCode"/>
                  <field name="myEncryptedString" as="encryptedString"/>
                  <field name="parent" as="parentEntity"/>
                  <where match="all">
                    <input name="str" field="myString"/>
                  </where>
                </select>
              </search>
              """);
          JPA.save(view);
        });

    Request request = new Request();
    request.setData(Map.of("__name", "secure-search", "str", "PlainText"));

    Response response = metaService.runSearch(request);
    Map<String, Object> result =
        ((List<Map<String, Object>>) (List<?>) response.getData())
            .stream()
                .filter(item -> savedEntityId.equals(item.get("id")))
                .findFirst()
                .orElseThrow();

    assertEquals(
        "EncodedOnlyText", result.get("encryptedString"), "Encrypted-only field should be exposed");
    assertFalse(
        result.containsKey("secureString"), "Encrypted password field should not be exposed");
    assertFalse(result.containsKey("entityCode"), "Password field should not be exposed");

    assertNotNull(result.get("parentEntity"), "Parent relational entity should be returned");
    assertTrue(result.get("parentEntity") instanceof Map, "Parent should be a nested map");
    Map<String, Object> parentMap = (Map<String, Object>) result.get("parentEntity");
    assertFalse(
        parentMap.containsKey("mySecureString"),
        "Nested encrypted password field in relational entity should not be exposed");
    assertFalse(
        parentMap.containsKey("code"),
        "Nested password field in relational entity should not be exposed");
  }

  @Test
  @Order(12)
  @SuppressWarnings("rawtypes")
  public void valueThatLooksEncryptedShouldBeEncryptedOnSave() {
    // the ciphertext of another value
    final String ciphertext = getStringEncryptor().encrypt("AnotherRecordSecret");
    final byte[] binaryCiphertext =
        getBytesEncryptor().encrypt("AnotherRecordSecret".getBytes(StandardCharsets.UTF_8));

    final long[] savedId = {0L};
    inTransaction(
        () -> {
          SecureEntity entity = new SecureEntity();
          entity.setMyEncryptedString(ciphertext);
          entity.setMySecureBinary(binaryCiphertext);
          JPA.save(entity);
          savedId[0] = entity.getId();
        });

    List rows =
        JPA.em()
            .createNativeQuery(
                "SELECT my_encrypted_string, my_secure_binary FROM secure_entity WHERE id = "
                    + savedId[0])
            .getResultList();
    Object[] data = (Object[]) rows.getFirst();

    // stored encrypted once more, never as given
    assertNotEquals(ciphertext, data[0].toString());
    assertEquals(ciphertext, getStringEncryptor().decrypt(data[0].toString()));
    assertFalse(Arrays.equals(binaryCiphertext, (byte[]) data[1]));
    assertArrayEquals(binaryCiphertext, getBytesEncryptor().decrypt((byte[]) data[1]));

    // reads back as given, not as the value it encrypts
    JPA.em().clear();
    SecureEntity entity = JPA.em().find(SecureEntity.class, savedId[0]);
    assertEquals(ciphertext, entity.getMyEncryptedString());
    assertArrayEquals(binaryCiphertext, entity.getMySecureBinary());
  }

  @Test
  @Order(13)
  public void forgedIterationCountShouldBeEncryptedOnSave() {
    final byte[] raw = Base64.getDecoder().decode(getStringEncryptor().encrypt("Forged"));
    ByteBuffer.wrap(raw).putInt(BytesEncryptorPbkdf2Sha256.PREFIX.length(), 60_000_000);
    final String forged = Base64.getEncoder().encodeToString(raw);

    final long[] savedId = {0L};
    inTransaction(
        () -> {
          SecureEntity entity = new SecureEntity();
          entity.setMyEncryptedString(forged);
          JPA.save(entity);
          savedId[0] = entity.getId();
        });

    // encrypted like any other value, so its header is never read: it reads back as given
    // without the 60,000,000 iterations
    JPA.em().clear();
    assertEquals(forged, JPA.em().find(SecureEntity.class, savedId[0]).getMyEncryptedString());
  }

  @Test
  @Order(14)
  @SuppressWarnings("rawtypes")
  public void encryptedValuesShouldShareTheSaltOfTheConverter() {
    final long[] savedIds = new long[2];
    inTransaction(
        () -> {
          for (int i = 0; i < savedIds.length; i++) {
            SecureEntity entity = new SecureEntity();
            entity.setMyEncryptedString("SharedSalt");
            JPA.save(entity);
            savedIds[i] = entity.getId();
          }
        });

    List rows =
        JPA.em()
            .createNativeQuery(
                "SELECT my_encrypted_string FROM secure_entity WHERE id IN ("
                    + savedIds[0]
                    + ", "
                    + savedIds[1]
                    + ")")
            .getResultList();
    final byte[] first = Base64.getDecoder().decode(rows.get(0).toString());
    final byte[] second = Base64.getDecoder().decode(rows.get(1).toString());

    // one salt, so one key derivation, for the values of the converter
    assertArrayEquals(saltOf(first), saltOf(second));
    // but each value has its own IV
    assertFalse(Arrays.equals(first, second));
  }

  /** Returns the salt stored in the header of an {@code $AESv1$} value. */
  private static byte[] saltOf(byte[] encrypted) {
    // prefix(7) + iterations(4) + salt_size(1) + iv_size(1)
    final int saltSize = Byte.toUnsignedInt(encrypted[11]);
    return Arrays.copyOfRange(encrypted, 13, 13 + saltSize);
  }
}
