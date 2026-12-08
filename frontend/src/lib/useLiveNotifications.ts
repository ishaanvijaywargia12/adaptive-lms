import { useEffect } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Client } from "@stomp/stompjs";
import SockJS from "sockjs-client";
import toast from "react-hot-toast";
import { getToken, websocketUrl } from "./auth";

/** Shows each new notification as it arrives and refreshes the notifications list. */
export function useLiveNotifications() {
  const queryClient = useQueryClient();

  useEffect(() => {
    const client = new Client({
      webSocketFactory: () => new SockJS(websocketUrl()),
      reconnectDelay: 5000,
      beforeConnect: async () => {
        client.connectHeaders = { Authorization: `Bearer ${await getToken()}` };
      },
      onConnect: () => {
        client.subscribe("/user/queue/notifications", (message) => {
          const { title } = JSON.parse(message.body);
          toast(title);
          queryClient.invalidateQueries({ queryKey: ["notifications"] });
        });
      },
    });
    client.activate();
    return () => { client.deactivate(); };
  }, [queryClient]);
}
