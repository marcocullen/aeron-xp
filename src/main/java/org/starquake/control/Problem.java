package org.starquake.control;

/**
 * Something wrong with a request or a saved file, in the form the panel gets it.
 *
 * @param pair  null if it is not about one, as are the next two
 * @param field the field's name in the JSON
 * @param text  for people
 */
record Problem(String pair, Integer tier, String field, String text) {
}
