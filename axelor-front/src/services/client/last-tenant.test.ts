import { vi } from "vitest";

import * as client from "./client";
import { getLastTenant, session, setLastTenant } from "./session";

describe("last tenant storage", () => {
  beforeEach(() => {
    localStorage.clear();
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("returns undefined when no tenant is stored and persists chosen tenant per base path", () => {
    window.history.replaceState({}, "", "/app-a/");
    expect(getLastTenant()).toBeUndefined();

    setLastTenant("tenb");
    expect(getLastTenant()).toBe("tenb");

    // Trailing slash normalizes to the same key
    window.history.replaceState({}, "", "/app-a");
    expect(getLastTenant()).toBe("tenb");

    // A different context path on the same origin has its own slot
    window.history.replaceState({}, "", "/app-b/");
    expect(getLastTenant()).toBeUndefined();
    setLastTenant("tenc");
    expect(getLastTenant()).toBe("tenc");

    window.history.replaceState({}, "", "/app-a/");
    expect(getLastTenant()).toBe("tenb");
  });

  it("stores the tenant on successful login and does not overwrite on failed login", async () => {
    setLastTenant("tena");

    // Failed login (401) must leave the stored tenant unchanged
    vi.spyOn(client, "request").mockResolvedValueOnce(
      new Response(null, { status: 401 }),
    );
    await expect(
      session.login(
        { username: "admin", password: "wrong" },
        { tenant: "tenb" },
      ),
    ).rejects.toBe(401);
    expect(getLastTenant()).toBe("tena");

    // Successful login (200) stores the chosen tenant
    vi.spyOn(client, "request")
      .mockResolvedValueOnce(
        new Response(JSON.stringify({}), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        }),
      )
      .mockResolvedValueOnce(
        new Response(JSON.stringify({ application: { author: "Axelor" } }), {
          status: 200,
          headers: { "Content-Type": "application/json" },
        }),
      );
    await session.login(
      { username: "admin", password: "secret" },
      { tenant: "tenb" },
    );
    expect(getLastTenant()).toBe("tenb");
  });
});
