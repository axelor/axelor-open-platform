import { interpolate } from "./utils";

describe("ImageLink interpolate", () => {
  const record = {
    id: 1,
    code: "logo",
    partner: { name: "Axelor" },
    tags: ["a", "b"],
  };

  it("should replace placeholders with record values", () => {
    expect(interpolate("img/{{code}}.png", record)).toBe("img/logo.png");
    expect(interpolate("img/{{ partner.name }}/{{id}}", record)).toBe(
      "img/Axelor/1",
    );
    expect(interpolate("img/{{tags[1]}}", record)).toBe("img/b");
    expect(interpolate("img/{{missing}}.png", record)).toBe("img/.png");
  });

  it("should not evaluate placeholders as code", () => {
    for (const text of [
      "{{typeof (class { static v = location }).v.href}}",
      "{{code.toUpperCase()}}",
      "{{id + 1}}",
      "{{constructor.constructor('return 1')()}}",
      "{{code.constructor.name}}",
      "{{__proto__}}",
    ]) {
      expect(interpolate(text, record)).toBe("");
    }
  });
});
