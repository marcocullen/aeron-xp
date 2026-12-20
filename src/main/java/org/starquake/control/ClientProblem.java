package org.starquake.control;

/**
 * Something wrong with a request to change clients, or with their saved file, in the form the page gets it.
 *
 * @param client its id. Null if it is not about one, as are the next two
 * @param pair   null for the setting for all pairs
 * @param field  the field's name in the JSON
 * @param text   for people
 */
record ClientProblem(Integer client, String pair, String field, String text) {
}
