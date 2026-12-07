import { QueryClient } from "@tanstack/react-query";
import { ApiError } from "../api/client";

export function newQueryClient() {
  return new QueryClient({
    defaultOptions: {
      queries: {
        refetchOnWindowFocus: false,
        // 4xx will not change by asking again (not found, not allowed); 5xx and network errors may
        retry: (failures, error) => !(error instanceof ApiError && error.status < 500) && failures < 2,
      },
    },
  });
}
