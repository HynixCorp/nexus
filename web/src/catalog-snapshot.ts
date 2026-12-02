import { fromJson, type JsonValue } from "@bufbuild/protobuf";
import { ListCatalogResponseSchema } from "./gen/nexus/v1/economy_pb";

declare const __NEXUS_PUBLIC_PRODUCTS__: JsonValue[];
declare const __NEXUS_CATALOG_TIME__: string;

// Only the public products section of the economy configuration enters the bundle.
export const snapshot = fromJson(ListCatalogResponseSchema, { products: __NEXUS_PUBLIC_PRODUCTS__ });
export const snapshotTime = new Date(__NEXUS_CATALOG_TIME__);
