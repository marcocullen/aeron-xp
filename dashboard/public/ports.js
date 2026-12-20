// The pages come from three services, on the same host and each on a port of its own. No DOM here.
//
// A page is told of every service that is not on its usual port, by name: ?control=9081&rfq=9083. It knows its own port from
// its address, and each link hands on all that the next page needs. So a page needs to be told only once.

const USUAL = { dashboard: '8082', control: '8081', rfq: '8083' };

/** Anything else in the address is a mistake, and then the usual one is the best guess. */
const asPort = (text) => (/^[1-9]\d{0,4}$/.test(text ?? '') && Number(text) <= 65535 ? text : null);

/**
 * @param service where the link leads
 * @param path    of the page there
 * @param own     the service that the page with the link came from
 * @param here    the address of that page, as a `URL` or `location`
 */
export function addressOf(service, path, own, here) {
    const told = new URLSearchParams(here.search);
    const portOf = (name) => (name === own ? here.port || '80' : asPort(told.get(name)) ?? USUAL[name]);
    const url = new URL(path, here.href);
    url.port = portOf(service);
    url.search = new URLSearchParams(Object.keys(USUAL).filter((name) => name !== service && portOf(name) !== USUAL[name])
        .map((name) => [name, portOf(name)])).toString();
    return url.href;
}
