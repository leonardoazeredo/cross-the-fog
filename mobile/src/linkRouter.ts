import type { useRouter } from "expo-router";

type LinkRouter = Pick<ReturnType<typeof useRouter>, "dismissTo" | "navigate">;

let held: LinkRouter | null = null;

/** Hands the links the router of a mounted root until the returned function is called. When Android rebuilds the
 *  activity, the new root mounts before the old one ends, so the old one's end must not take the new router away. */
export function holdLinkRouter(router: LinkRouter): () => void {
  held = router;
  return () => {
    if (held === router) held = null;
  };
}

/** Closes what lies over the map and opens [href] there, so there is one map and no open screen changes its place.
 *  The link is lost while no root is mounted, and for a moment after one is: React holds the first screen back for about
 *  300 ms. */
export function openFromMap(href: "/" | "/about" | "/pair"): void {
  held?.dismissTo("/");
  if (href !== "/") held?.navigate(href);
}
