/** What notification-service sends for an order (always the full picture, never a diff). */
export type Stage =
  | "PLACED" | "PICKING" | "PACKED" | "COURIER_ASSIGNED" | "COURIER_AT_STORE" | "ON_THE_WAY" | "DELIVERED" | "CANCELLED";

export type TrackingUpdate = {
  orderId: string;
  stage: Stage;
  message: string;
  orderStatus: string;
  deliveryStatus: string;
  courierId?: string | null;
  courierEta?: string | null;
  courierPosition?: { lat: number; lng: number; at: string } | null;
  updatedAt: string;
};

export const STAGES: { stage: Stage; label: string }[] = [
  { stage: "PLACED", label: "Placed" },
  { stage: "PICKING", label: "Picking" },
  { stage: "PACKED", label: "Packed" },
  { stage: "COURIER_ASSIGNED", label: "Courier coming" },
  { stage: "COURIER_AT_STORE", label: "Courier at store" },
  { stage: "ON_THE_WAY", label: "On the way" },
  { stage: "DELIVERED", label: "Delivered" },
];
