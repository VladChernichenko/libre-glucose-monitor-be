package che.glucosemonitorbe.service.nutrition.catalog.sydney;

/** One parsed row of the University of Sydney GI database export. */
public record SydneyGiRow(String foodId, String name, double gi, Double gl, Double serveG,
                          Double carbsPerServe, String country, String reference) {}
