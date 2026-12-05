// Fails the flow when the stand-in is not answering on the host, so a run never starts against a build and a host
// that were not set up for it. The port is the one scripts/standin.ts defaults to; pass -e STANDIN_PORT=<port> for another.
const port = typeof STANDIN_PORT === "undefined" ? 8787 : STANDIN_PORT;
const res = http.get("http://127.0.0.1:" + port + "/elevation/terrarium/12/0/0.png");
if (!res.ok)
  throw new Error("the stand-in does not answer on port " + port + ": start scripts/standin.ts");
