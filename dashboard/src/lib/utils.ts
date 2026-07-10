import { clsx, type ClassValue } from "clsx";
import { twMerge } from "tailwind-merge";

/** The shadcn class combiner — every component composes classes through this. */
export function cn(...inputs: ClassValue[]) {
  return twMerge(clsx(inputs));
}
