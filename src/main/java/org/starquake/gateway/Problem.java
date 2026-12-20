package org.starquake.gateway;

/**
 * Something wrong with a request, in the form the page gets it.
 *
 * @param field the field's name in the JSON. Null if it is not about one
 * @param text  for people
 */
record Problem(String field, String text) {
}
