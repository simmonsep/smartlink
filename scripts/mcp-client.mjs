#!/usr/bin/env node
// Real MCP client probe for SmartLink, using the official MCP SDK (Streamable HTTP transport).
//
//   npm i @modelcontextprotocol/sdk          # once
//   node scripts/mcp-client.mjs <baseUrl> <token> <shortCode> <otherUserToken>
//
// Prints, for every tool, the sanitised request/response and the negative cases (missing token,
// invalid arguments, a link the caller does not own). Nothing but the tool results is printed; the
// tokens themselves are never echoed.

import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";

const [, , baseUrl = "http://localhost:8080", token = "", shortCode = "", otherToken = ""] = process.argv;
const endpoint = `${baseUrl.replace(/\/$/, "")}/mcp`;

const heading = (text) => console.log(`\n===== ${text} =====`);
const failures = [];
const assertEq = (label, actual, expected) => {
  if (String(actual) === String(expected)) {
    console.log(`  [PASS] ${label} = ${actual}`);
  } else {
    console.log(`  [FAIL] ${label} = ${actual} (expected ${expected})`);
    failures.push(label);
  }
};
const truncate = (value, limit = 700) => {
  const text = typeof value === "string" ? value : JSON.stringify(value);
  return text.length > limit ? `${text.slice(0, limit)}…(truncated, ${text.length} chars)` : text;
};

async function connectWith(authHeader) {
  const transport = new StreamableHTTPClientTransport(new URL(endpoint), {
    requestInit: authHeader ? { headers: { Authorization: authHeader } } : undefined,
  });
  const client = new Client({ name: "smartlink-probe", version: "1.0.0" }, { capabilities: {} });
  await client.connect(transport);
  return { client, transport };
}

async function main() {
  console.log(`client: @modelcontextprotocol/sdk (StreamableHTTPClientTransport)`);
  console.log(`endpoint: ${endpoint}`);

  // ---- 1. handshake and tool discovery -------------------------------------------
  heading("1. 连接与工具发现");
  const { client, transport } = await connectWith(`Bearer ${token}`);
  console.log(`serverInfo: ${truncate(client.getServerVersion(), 200)}`);
  const listed = await client.listTools();
  assertEq("工具数量", listed.tools.length, 3);
  for (const tool of listed.tools) {
    console.log(`tool: ${tool.name} — ${truncate(tool.description, 120)}`);
    console.log(`  required: ${JSON.stringify(tool.inputSchema?.required ?? [])}`);
  }

  // ---- 2. call every tool ---------------------------------------------------------
  heading("2. 三个工具实调（所有者身份）");
  const calls = [
    ["get_short_link", { shortCode }],
    ["get_traffic_stats", { shortCode, granularity: "HOUR" }],
    ["detect_traffic_anomaly", { shortCode }],
  ];
  for (const [name, args] of calls) {
    const result = await client.callTool({ name, arguments: args });
    const isError = result.isError === true;
    console.log(`\ncall ${name} -> isError=${isError}`);
    assertEq(`工具 ${name} 调用成功`, isError, false);
    for (const item of result.content ?? []) {
      console.log(`  ${item.type}: ${truncate(item.text, 600)}`);
    }
  }

  // ---- 3. negative: invalid arguments --------------------------------------------
  heading("3. 负例一：非法参数");
  for (const [name, args] of [
    ["get_traffic_stats", { shortCode: "does-not-exist-at-all" }],
    ["get_traffic_stats", { shortCode, granularity: "YEAR" }],
    ["detect_traffic_anomaly", { shortCode, window: "tomorrow" }],
  ]) {
    try {
      const result = await client.callTool({ name, arguments: args });
      console.log(`call ${name} ${JSON.stringify(args)} -> isError=${result.isError === true}`);
      assertEq(`非法参数被拒 ${name}`, result.isError === true, true);
      for (const item of result.content ?? []) {
        console.log(`  ${item.type}: ${truncate(item.text, 300)}`);
      }
    } catch (error) {
      console.log(`call ${name} ${JSON.stringify(args)} -> thrown: ${truncate(String(error), 300)}`);
    }
  }

  // ---- 4. negative: not the owner --------------------------------------------------
  if (otherToken) {
    heading("4. 负例二：非所有者访问");
    try {
      const other = await connectWith(`Bearer ${otherToken}`);
      const result = await other.client.callTool({
        name: "get_traffic_stats",
        arguments: { shortCode },
      });
      console.log(`isError=${result.isError === true}`);
      assertEq("非所有者被拒", result.isError === true, true);
      for (const item of result.content ?? []) {
        console.log(`  ${item.type}: ${truncate(item.text, 300)}`);
      }
      await other.transport.close();
    } catch (error) {
      console.log(`thrown: ${truncate(String(error), 300)}`);
    }
  }

  await transport.close();

  // ---- 5. negative: no token ------------------------------------------------------
  heading("5. 负例三：缺少令牌");
  try {
    const anonymous = await connectWith(null);
    console.log(`unexpectedly connected: ${truncate(anonymous.client.getServerVersion(), 120)}`);
    await anonymous.transport.close();
  } catch (error) {
    console.log(`rejected as expected: ${truncate(String(error), 300)}`);
    assertEq("缺少令牌被拒（HTTP 401）", String(error).includes("401"), true);
  }

  console.log();
  if (failures.length > 0) {
    console.log(`### 结果：${failures.length} 条断言失败 -> ${failures.join(", ")}`);
    process.exit(1);
  }
  console.log("### 结果：全部断言通过");
}

main().catch((error) => {
  console.error("probe failed:", error);
  process.exit(1);
});
