import { createServer, type Server } from "node:http";
import { answerTo } from "./streets.js";
import { terrariumTile } from "./terrarium.js";

// The stand-in for the street and elevation hosts that the e2e flows run against, so they are repeatable and can
// gate a change. It answers the Overpass POSTs, the terrarium tile GETs and CORS preflights with made-up data, and
// 404s anything else. It keeps nothing of what it is asked.

// A real street request is a few KiB; the cap keeps a stray client from filling the host's memory.
const MAX_BODY = 64 * 1024;

const CORS = {
  "access-control-allow-origin": "*",
  "access-control-allow-methods": "GET, POST, OPTIONS",
  "access-control-allow-headers": "content-type",
};

export function createStandIn(): Server {
  return createServer((req, res) => {
    const url = new URL(req.url ?? "/", "http://stand-in");
    if (req.method === "OPTIONS") {
      res.writeHead(204, CORS).end();
      return;
    }
    // Matched by prefix: the page's NextGIS URL carries the key in its path, and the query comes as form `data`.
    if (req.method === "POST" && url.pathname.startsWith("/overpass")) {
      const chunks: Buffer[] = [];
      let size = 0;
      let refused = false;
      req.on("data", (c: Buffer) => {
        size += c.length;
        if (size > MAX_BODY) {
          if (!refused) {
            refused = true;
            res.writeHead(413, { ...CORS, connection: "close" }).end();
          }
          return;
        }
        chunks.push(c);
      });
      req.on("end", () => {
        if (refused) return;
        const query = new URLSearchParams(Buffer.concat(chunks).toString("utf8")).get("data") ?? "";
        const body = JSON.stringify(answerTo(query));
        res.writeHead(200, { ...CORS, "content-type": "application/json" }).end(body);
      });
      return;
    }
    const tile = /^\/elevation\/terrarium\/(\d+)\/(\d+)\/(\d+)\.png$/.exec(url.pathname);
    if (req.method === "GET" && tile) {
      res
        .writeHead(200, { ...CORS, "content-type": "image/png" })
        .end(terrariumTile(Number(tile[2]), Number(tile[3])));
      return;
    }
    res.writeHead(404, CORS).end();
  });
}
