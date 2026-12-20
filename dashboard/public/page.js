// What all pages have in common.
import { addressOf } from './ports.js';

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

for (const link of document.querySelectorAll('a[data-service]')) {
    link.href = addressOf(link.dataset.service, link.dataset.path, document.documentElement.dataset.service, location);
}

$('theme').value = document.documentElement.dataset.theme;
$('theme').addEventListener('change', (event) => {
    document.documentElement.dataset.theme = event.target.value;
    localStorage.setItem('theme', event.target.value);
});
