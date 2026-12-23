export type Nullable<T> = T | null;

export type DatabaseEngine = "MYSQL" | "POSTGRESQL";

export type DatabaseEnvironment =
  | "LOCAL"
  | "DEV"
  | "STAGING"
  | "PRODUCTION"
  | string;

export type DateTimeString = string;
