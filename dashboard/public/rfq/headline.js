// What stands above the answer, and whether the answer belongs to the question at hand. No DOM here.

/** Only what is asked counts, and not when. `one` and `other` are requests with their fields in the same order, as from `read`. */
const isSame = (one, other) => JSON.stringify(one) === JSON.stringify(other);

/**
 * An answer stays on the page until there is a newer one, so it can belong to another question than the one in the form or the newest
 * one asked. Then the heading has to say so: nobody may take a seller's price for a buyer's. Asking the same again changes nothing here.
 *
 * @param asker   its `shown`, `waiting` and `keeping`
 * @param request what the form would ask now. With something missing it is another question too
 * @param late    whether the one that is out has taken so long that we say so
 * @return `{ earlier, asked, level, title, text, answer }`, with `asked` for the small line above the title
 */
export function headline({ shown, waiting, keeping }, request, late) {
    if (!shown) {
        return late ? { earlier: false, asked: waiting.question.text, level: 'info', title: 'Waiting for an answer', text: '', answer: null }
            : { earlier: false, asked: '', level: '', title: 'Nothing asked yet', text: 'Pick a client and what it wants, and press Ask.', answer: null };
    }
    const { question, outcome: { level, title, text, answer } } = shown;
    const isOut = waiting !== null && !isSame(waiting.question.request, question.request);
    if (isOut || !isSame(request, question.request)) {
        return {
            earlier: true, asked: title, level: 'info', text, answer,
            title: `Earlier question: ${question.text}. ${isOut || keeping ? 'Waiting for the new one' : 'Press Ask for the new one'}`,
        };
    }
    // Whoever pressed Ask sees that it did something. Not while it keeps asking, or it would come and go with each question.
    return { earlier: false, asked: `${question.text}${late && !keeping ? '. Asked again, waiting' : ''}`, level, title, text, answer };
}
