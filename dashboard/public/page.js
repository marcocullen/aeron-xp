// What the dashboard and the control panel have in common.

export const $ = (id) => document.getElementById(id);

/** An element with text or children. Names come off the network, so nothing here is ever parsed as HTML. */
export function el(tag, className = '', ...children) {
    const element = document.createElement(tag);
    if (className) {
        element.className = className;
    }
    element.append(...children);
    return element;
}

// The pages come from several services, on the same host. If they are not on their usual ports, the address says where the
// other one is: ?other=9081. A link to a page of the same service, `data-keep`, hands that on.
const other = new URLSearchParams(location.search).get('other');
for (const link of document.querySelectorAll('a[data-port]')) {
    const url = new URL(link.dataset.path, location.href);
    url.port = other ?? link.dataset.port;
    if (other) {
        url.search = `other=${location.port}`;
    }
    link.href = url.href;
}

for (const link of other ? document.querySelectorAll('a[data-keep]') : []) {
    const url = new URL(link.href);
    url.search = `other=${other}`;
    link.href = url.href;
}

$('theme').value = document.documentElement.dataset.theme;
$('theme').addEventListener('change', (event) => {
    document.documentElement.dataset.theme = event.target.value;
    localStorage.setItem('theme', event.target.value);
});
