import { $, el } from '../page.js';
import { write } from './blotter.js';

/** Asks in the dialog `#ask`, and does it on yes. */
export function ask(title, lines, yes, className, act, yesFirst = false) {
    write($('ask-title'), title);
    $('ask-list').replaceChildren(...lines.map((line) => el('li', '', line)));
    write($('ask-yes'), yes);
    $('ask-yes').className = className;
    $('ask-yes').onclick = () => {
        $('ask').close();
        act();
    };
    $('ask').showModal();
    $(yesFirst ? 'ask-yes' : 'ask-no').focus();
}

$('ask-no').addEventListener('click', () => $('ask').close());
