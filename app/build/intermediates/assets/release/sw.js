self.addEventListener("install", e => {
  console.log("Service Worker installed");
});
self.addEventListener("activate", e => {
  console.log("Service Worker activated");
});
self.addEventListener("fetch", e => {
  // default network fetch, कोई caching नहीं
});
