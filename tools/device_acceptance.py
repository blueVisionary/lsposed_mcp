"""Exercise the deployed MCP tools and retain bounded device evidence."""

import argparse
import asyncio
import json
from pathlib import Path

from mcp import ClientSession
from mcp.client.streamable_http import streamable_http_client


async def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("operation", choices=["connect", "probe", "run", "apply", "start", "status", "stop"])
    parser.add_argument("--serial", default="99b2b08")
    parser.add_argument("--package", default="com.bKash.customerapp")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--rules", type=Path)
    parser.add_argument("--seconds", type=int, default=10)
    arguments = parser.parse_args()
    arguments.output.mkdir(parents=True, exist_ok=True)
    context_path = arguments.output / "context.json"
    context = json.loads(context_path.read_text()) if context_path.exists() else {}
    async with streamable_http_client("http://127.0.0.1:8000/mcp") as streams:
        async with ClientSession(streams[0], streams[1]) as session:
            await session.initialize()

            async def call(name, parameters):
                result = await session.call_tool(name, parameters)
                data = result.structuredContent
                if data is None:
                    data = [item.text for item in result.content if hasattr(item, "text")]
                record = {"tool": name, "error": result.isError, "result": data}
                with (arguments.output / "calls.jsonl").open("a") as output:
                    output.write(json.dumps(record, ensure_ascii=False) + "\n")
                print(json.dumps(record, ensure_ascii=False), flush=True)
                if result.isError:
                    raise RuntimeError(f"{name} failed")
                return data.get("result", data) if isinstance(data, dict) else data

            if arguments.operation == "connect":
                hello = await call("connect_adb", {"serial": arguments.serial})
                context["device_id"] = hello["deviceId"]
                context_path.write_text(json.dumps(context))
            elif arguments.operation == "probe":
                await call("probe_device", {"device_id": context["device_id"]})
            elif arguments.operation == "run":
                lease = await call("reserve_device", {"device_id": context["device_id"], "ttl_seconds": 1800})
                context.update(session_id=lease["session_id"], lease_token=lease["token"])
                context_path.write_text(json.dumps(context))
                rules = json.loads(arguments.rules.read_text())
                task = await call("create_analysis", {key: context[key] for key in ("device_id", "session_id", "lease_token")}
                                  | {"package_name": arguments.package, "rules": rules})
                context["task_id"] = task["task_id"]
                context["generation"] = task["generation"]
                context_path.write_text(json.dumps(context))
                await call("start_analysis", {key: context[key] for key in ("task_id", "session_id", "lease_token")})
                await asyncio.sleep(arguments.seconds)
                await call("get_hook_status", {key: context[key] for key in ("task_id", "session_id", "lease_token")})
                await call("query_events", {key: context[key] for key in ("device_id", "session_id", "lease_token")} | {"limit": 1000})
            elif arguments.operation == "apply":
                result = await call("apply_rules", {key: context[key] for key in ("task_id", "session_id", "lease_token")}
                                    | {"base_generation": context["generation"], "rules": json.loads(arguments.rules.read_text())})
                context["generation"] = result["generation"]
                context_path.write_text(json.dumps(context))
                await asyncio.sleep(arguments.seconds)
            elif arguments.operation == "start":
                await call("start_analysis", {key: context[key] for key in ("task_id", "session_id", "lease_token")})
                await asyncio.sleep(arguments.seconds)
            elif arguments.operation == "status":
                await call("get_hook_status", {key: context[key] for key in ("task_id", "session_id", "lease_token")})
                await call("query_events", {key: context[key] for key in ("device_id", "session_id", "lease_token")} | {"limit": 1000})
            elif arguments.operation == "stop":
                await call("stop_analysis", {key: context[key] for key in ("task_id", "session_id", "lease_token")})
                await call("release_device", {key: context[key] for key in ("device_id", "session_id", "lease_token")})
                for key in ("task_id", "session_id", "lease_token"):
                    context.pop(key, None)
                context_path.write_text(json.dumps(context))


if __name__ == "__main__":
    asyncio.run(main())
