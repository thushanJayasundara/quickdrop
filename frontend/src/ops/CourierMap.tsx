import "leaflet/dist/leaflet.css";
import { Circle, CircleMarker, MapContainer, TileLayer, Tooltip } from "react-leaflet";
import type { MapCourier } from "../api/couriers";

type Props = {
  store: { name: string; lat: number; lng: number };
  couriers: MapCourier[];
  /** The dispatch radius drawn around the store, in meters. */
  radiusMeters: number;
};

const FREE = "#14b8a6";
const BUSY = "#f59e0b";

/**
 * The store and its couriers on OpenStreetMap. Circle markers instead of image pins: no icon
 * files to bundle, and the colour carries the status (free / on a delivery).
 * Positions refresh by polling; Leaflet moves the markers in place.
 */
export function CourierMap({ store, couriers, radiusMeters }: Props) {
  return (
    <MapContainer center={[store.lat, store.lng]} zoom={13} scrollWheelZoom={false} className="map">
      <TileLayer
        url="https://tile.openstreetmap.org/{z}/{x}/{y}.png"
        attribution='&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors'
        maxZoom={19}
      />
      <Circle center={[store.lat, store.lng]} radius={radiusMeters}
        pathOptions={{ color: "#78716c", weight: 1, fillOpacity: 0.04, dashArray: "4 6" }} />
      <CircleMarker center={[store.lat, store.lng]} radius={10}
        pathOptions={{ color: "#fafaf9", weight: 3, fillColor: "#0f766e", fillOpacity: 1 }}>
        <Tooltip permanent direction="top" offset={[0, -10]}>{store.name}</Tooltip>
      </CircleMarker>
      {couriers.map((c) => (
        <CircleMarker key={c.courierId} center={[c.lat, c.lng]} radius={7}
          pathOptions={{ color: "#1c1917", weight: 2, fillColor: c.status === "BUSY" ? BUSY : FREE, fillOpacity: 1 }}>
          <Tooltip>
            <strong>{c.name}</strong> · {c.vehicle.toLowerCase()}<br />
            {c.status === "BUSY" ? "on a delivery" : "free"} · {formatDistance(c.distanceMeters)} from the store
          </Tooltip>
        </CircleMarker>
      ))}
    </MapContainer>
  );
}

function formatDistance(m: number): string {
  return m < 1000 ? `${m} m` : `${(m / 1000).toFixed(1)} km`;
}
