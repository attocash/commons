if (require("node:path").basename(config.basePath) === "commons-commons-node-remote-test") {
  const { WebSocketServer } = require("ws");

  function installNodeRemoteSocketFixture(webServer, emitter) {
    const server = new WebSocketServer({ noServer: true });
    const upgrade = (request, socket, head) => {
      if (request.url === "/commons-node-remote-test/v2/stream") {
        server.handleUpgrade(request, socket, head, (connection) => server.emit("connection", connection));
      }
    };

    server.on("connection", (socket) => {
      const send = (frame) => socket.send(JSON.stringify(frame));
      socket.once("message", (data) => {
        const command = JSON.parse(data.toString());
        const request = command.request;
        const addresses = request?.body?.addresses;
        if (command.type !== "subscribe" || request?.method !== "POST" || request.path !== "/v2/accounts/stream" ||
            !Array.isArray(addresses) || addresses.length !== 1) {
          send({ type: "error", status: 400, message: "Expected a subscription for one account" });
          return;
        }

        const [address] = addresses;
        socket.once("message", (data) => {
          const acknowledgement = JSON.parse(data.toString());
          if (acknowledgement.type !== "ack" || acknowledgement.sequence !== "1") {
            send({ type: "error", status: 400, message: "Expected an acknowledgement for account sequence 1" });
            return;
          }
          send({ type: "complete" });
        });

        send({ type: "subscribed" });
        send({ type: "heartbeat" });
        send({
          type: "data",
          sequence: "1",
          data: {
            address,
            representativeAddress: address,
            network: "LOCAL",
            version: 0,
            height: 2,
            balance: 7,
            lastTransactionHash: "03".repeat(32),
            lastTransactionTimestamp: 1700000000000
          }
        });
      });
    });

    webServer.on("upgrade", upgrade);
    emitter.on("exit", (done) => {
      webServer.removeListener("upgrade", upgrade);
      for (const socket of server.clients) socket.terminate();
      server.close(() => done());
    });
  }

  installNodeRemoteSocketFixture.$inject = ["webServer", "emitter"];
  config.plugins.push({ "framework:node-remote-websocket": ["factory", installNodeRemoteSocketFixture] });
  config.frameworks.push("node-remote-websocket");
}
